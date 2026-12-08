import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.Period;
import java.util.*;
import java.util.function.Function;

/** PitchQuant website: shows data/players_2025-26.csv with search, filters and sorting.
 *  Run with:  java Server.java   then open http://localhost:8080 */
public class Server {
    /** The season shown. The data file is data/players_<SEASON>.csv. */
    static final String SEASON = "2025-26";
    /** Ages are calculated as of this date (end of the 2025/26 season window). */
    static final LocalDate AS_OF = LocalDate.of(2026, 6, 30);

    /** One player. A record is a short way to write a read-only data class. */
    record Player(String name, String club, String position, LocalDate born,
                  int minutes, int goals, int assists, Long valueEur,
                  String valueDate, String url, String sub) {
        Integer age() { return born == null ? null : Period.between(born, AS_OF).getYears(); }
        Double per90(int count) { return minutes == 0 ? null : count * 90.0 / minutes; }
        Double contributions90() { return per90(goals + assists); }
    }

    static final List<Player> PLAYERS = new ArrayList<>();
    /** Each player's position in PLAYERS. Used in the address of his page: /player?i=12 */
    static final Map<Player, Integer> INDEX = new IdentityHashMap<>();
    static String loadMessage = "";   // shown on the page if something is wrong
    static String newestValueDate = "";

    // ---------- baseline model ----------
    /** Baseline estimate for each player: the median value of players with the same
     *  position and age group, NOT counting the player himself ("leave one out"). */
    static final Map<Player, Long> BASELINE = new IdentityHashMap<>();
    static final int MIN_GROUP = 5;              // a group needs at least 5 other players
    static String baselineNote = "not calculated";

    static String ageGroup(Integer age) {
        if (age == null) return null;
        if (age <= 20) return "20 or younger";
        if (age <= 23) return "21-23";
        if (age <= 26) return "24-26";
        if (age <= 29) return "27-29";
        return "30 or older";
    }

    /** Median of the list after removing one copy of "own". Too few players -> null. */
    static Long medianWithout(List<Long> values, Long own) {
        if (values == null) return null;
        List<Long> copy = new ArrayList<>(values);
        if (own != null) copy.remove(own);       // removes just one matching value
        if (copy.size() < MIN_GROUP) return null;
        Collections.sort(copy);
        int n = copy.size();
        return n % 2 == 1 ? copy.get(n / 2) : (copy.get(n / 2 - 1) + copy.get(n / 2)) / 2;
    }

    static void computeBaseline() {
        Map<String, List<Long>> byGroup = new HashMap<>();   // "FW|24-26" -> values
        Map<String, List<Long>> byPosition = new HashMap<>(); // "FW" -> values
        for (Player p : PLAYERS) {
            if (p.valueEur() == null || p.position().isEmpty()) continue;
            byPosition.computeIfAbsent(p.position(), k -> new ArrayList<>()).add(p.valueEur());
            if (ageGroup(p.age()) != null)
                byGroup.computeIfAbsent(p.position() + "|" + ageGroup(p.age()), k -> new ArrayList<>()).add(p.valueEur());
        }
        List<Double> errors = new ArrayList<>();
        for (Player p : PLAYERS) {
            if (p.position().isEmpty()) continue;
            Long estimate = medianWithout(byGroup.get(p.position() + "|" + ageGroup(p.age())), p.valueEur());
            if (estimate == null) estimate = medianWithout(byPosition.get(p.position()), p.valueEur());
            if (estimate == null) continue;
            BASELINE.put(p, estimate);
            if (p.valueEur() != null) errors.add(Math.abs(estimate - p.valueEur()) / 1_000_000.0);
        }
        if (errors.isEmpty()) { baselineNote = "not enough players with a market value"; return; }
        Collections.sort(errors);
        double median = errors.size() % 2 == 1 ? errors.get(errors.size() / 2)
                : (errors.get(errors.size() / 2 - 1) + errors.get(errors.size() / 2)) / 2;
        double mean = errors.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        baselineNote = String.format(Locale.US,
                "checked on %d players: median error €%.1fm, average error €%.1fm", errors.size(), median, mean);
    }

    /** Gap (%) = (baseline - reported value) / reported value x 100. */
    static Double gap(Player p) {
        Long base = BASELINE.get(p);
        if (base == null || p.valueEur() == null || p.valueEur() == 0) return null;
        return (base - p.valueEur()) * 100.0 / p.valueEur();
    }

    static String gapCell(Player p) {
        Double g = gap(p);
        if (g == null) return "<td class=\"n\">N/A</td>";
        return "<td class=\"n " + (g >= 0 ? "pos" : "neg") + "\">" + String.format(Locale.US, "%+.0f%%", g) + "</td>";
    }

    // ---------- regression model (estimates made by Model.java) ----------
    /** Regression estimate for each player, read from data/model_<SEASON>.csv. */
    static final Map<Player, Long> MODEL = new IdentityHashMap<>();
    static String modelNote = "not loaded. Run: java Model.java";
    static double modelMedianError = 0;      // in EUR millions, measured out-of-sample
    static final long MIN_VALUE_FOR_VERDICT = 5_000_000;  // tiny values give huge, meaningless percentages
    static final double VERDICT_PCT = 15;                 // +-15% counts as "fair"

    /** Reads Model.java's output. Players are matched by name + club + minutes. */
    static void loadModel() throws IOException {
        Path file = Path.of("data", "model_" + SEASON + ".csv");
        if (!Files.exists(file)) return;
        Map<String, Long> estimates = new HashMap<>();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            String[] f = lines.get(i).split(",", -1);
            try {
                if (f.length < 9 || f[8].isBlank()) continue;
                estimates.put(f[0] + "|" + f[1] + "|" + f[4].trim(), (long) Double.parseDouble(f[8].trim()));
            } catch (RuntimeException e) { /* skip a bad row */ }
        }
        List<Double> errors = new ArrayList<>();
        for (Player p : PLAYERS) {
            Long estimate = estimates.get(p.name() + "|" + p.club() + "|" + p.minutes());
            if (estimate == null) continue;
            MODEL.put(p, estimate);
            if (p.valueEur() != null) errors.add(Math.abs(estimate - p.valueEur()) / 1_000_000.0);
        }
        if (errors.isEmpty()) {
            modelNote = "file found but it does not match the player list. Run: java Model.java";
            return;
        }
        Collections.sort(errors);
        double median = errors.size() % 2 == 1 ? errors.get(errors.size() / 2)
                : (errors.get(errors.size() / 2 - 1) + errors.get(errors.size() / 2)) / 2;
        modelMedianError = median;
        modelNote = String.format(Locale.US,
                "checked on %d players (each predicted by a model that never saw him): median error €%.1fm", errors.size(), median);
    }

    /** Model gap (%) = (model - reported value) / reported value x 100. */
    static Double modelGap(Player p) {
        Long model = MODEL.get(p);
        if (model == null || p.valueEur() == null || p.valueEur() == 0) return null;
        return (model - p.valueEur()) * 100.0 / p.valueEur();
    }

    static String modelGapCell(Player p) {
        Double g = modelGap(p);
        if (g == null) return "<td class=\"n\">N/A</td>";
        return "<td class=\"n " + (g >= 0 ? "pos" : "neg") + "\">" + String.format(Locale.US, "%+.0f%%", g) + "</td>";
    }

    /** "under", "over", "fair", or "na" (no estimate, or value below the minimum). */
    static String verdictKey(Player p) {
        Double g = modelGap(p);
        if (g == null || p.valueEur() < MIN_VALUE_FOR_VERDICT) return "na";
        if (g >= VERDICT_PCT) return "under";
        if (g <= -VERDICT_PCT) return "over";
        return "fair";
    }

    static String verdictCell(Player p) {
        return switch (verdictKey(p)) {
            case "under" -> "<td class=\"pos\">Undervalued?</td>";
            case "over" -> "<td class=\"neg\">Overvalued?</td>";
            case "fair" -> "<td class=\"fair\">Fair</td>";
            default -> "<td class=\"fair\">N/A</td>";
        };
    }

    public static void main(String[] args) throws IOException {
        loadPlayers();
        // On a hosting service, PORT is set and the server must accept outside traffic.
        String portText = System.getenv("PORT");
        int port = portText == null ? 8080 : Integer.parseInt(portText);
        InetSocketAddress address = portText == null
                ? new InetSocketAddress(InetAddress.getLoopbackAddress(), port)
                : new InetSocketAddress(port);

        HttpServer server = HttpServer.create(address, 0);
        server.createContext("/", Server::handle);
        server.start();
        System.out.println(PLAYERS.size() + " players loaded. Open http://localhost:" + port);
        System.out.println("Press Control + C to stop.");
    }

    // ---------- data ----------

    static void loadPlayers() throws IOException {
        Path file = Path.of("data", "players_" + SEASON + ".csv");
        if (!Files.exists(file)) {
            loadMessage = file + " was not found. Run: java BuildCsv.java";
            return;
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int skipped = 0;
        for (int i = 1; i < lines.size(); i++) {          // line 0 is the header
            if (lines.get(i).isBlank()) continue;
            String[] f = lines.get(i).split(",", -1);     // -1 keeps empty cells
            try {
                if (f.length < 11) throw new IllegalArgumentException("columns");
                LocalDate born = f[4].isBlank() ? null : LocalDate.parse(f[4].trim());
                Long value = f[8].isBlank() ? null : (long) Double.parseDouble(f[8].trim());
                PLAYERS.add(new Player(f[0], f[1], f[3], born,
                        Integer.parseInt(f[5].trim()), Integer.parseInt(f[6].trim()),
                        Integer.parseInt(f[7].trim()), value, f[9].trim(), f[10].trim(),
                        f.length > 11 ? f[11].trim() : ""));
                if (f[9].trim().compareTo(newestValueDate) > 0) newestValueDate = f[9].trim();
            } catch (RuntimeException e) {
                skipped++;                                 // never crash on one bad row
            }
        }
        for (int k = 0; k < PLAYERS.size(); k++) INDEX.put(PLAYERS.get(k), k);
        computeBaseline();
        loadModel();
        if (skipped > 0) loadMessage = skipped + " rows in the CSV could not be read and were skipped.";
        if (PLAYERS.isEmpty() && loadMessage.isEmpty())
            loadMessage = "The data file has no players yet. Run: java BuildCsv.java";
    }

    // ---------- request handling ----------

    static void handle(HttpExchange ex) throws IOException {
        try {
            String method = ex.getRequestMethod();
            if (!method.equals("GET") && !method.equals("HEAD")) {
                send(ex, 405, "Method not allowed", method);
            } else {
                String path = ex.getRequestURI().getPath();
                Map<String, String> params = query(ex.getRequestURI().getRawQuery());
                if (path.equals("/")) {
                    send(ex, 200, homePage(), method);
                } else if (path.equals("/players")) {
                    send(ex, 200, page(params), method);
                } else if (path.equals("/chart")) {
                    send(ex, 200, chartPage(), method);
                } else if (path.equals("/squad")) {
                    send(ex, 200, squadPage(params), method);
                } else if (path.equals("/player") && playerById(params.get("i")) != null) {
                    send(ex, 200, playerPage(playerById(params.get("i"))), method);
                } else {
                    send(ex, 404, "Page not found. <a href=\"/players\">Back to all players</a>", method);
                }
            }
        } catch (RuntimeException e) {
            e.printStackTrace();
            send(ex, 500, "Something went wrong on the server.", ex.getRequestMethod());
        }
    }

    static void send(HttpExchange ex, int status, String html, String method) throws IOException {
        byte[] body = (html.startsWith("<!doctype") ? html
                : "<!doctype html><meta charset=\"utf-8\"><body style=\"font-family:sans-serif\">" + html)
                .getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        if (method.equals("HEAD")) {
            ex.sendResponseHeaders(status, -1);
        } else {
            ex.sendResponseHeaders(status, body.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(body); }
        }
        ex.close();
    }

    /** "a=1&b=2" -> map. Keeps the first value of each name. */
    static Map<String, String> query(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null) return map;
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            String key = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
            String value = kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "";
            map.putIfAbsent(key, value);
        }
        return map;
    }

    // ---------- sorting ----------

    /** Sort by one column. Players with a missing value always go last. */
    static <T extends Comparable<T>> Comparator<Player> by(Function<Player, T> column, boolean desc) {
        Comparator<T> order = desc ? Comparator.reverseOrder() : Comparator.naturalOrder();
        return Comparator.comparing(column, Comparator.nullsLast(order));
    }

    static Comparator<Player> comparator(String key, boolean desc) {
        Comparator<Player> main = switch (key) {
            case "name" -> by(p -> p.name().toLowerCase(Locale.ROOT), desc);
            case "club" -> by(p -> p.club().toLowerCase(Locale.ROOT), desc);
            case "pos" -> by(Player::position, desc);
            case "role" -> by(p -> ROLE_OF.getOrDefault(p.sub(), "~"), desc);
            case "age" -> by(Player::age, desc);
            case "minutes" -> by(Player::minutes, desc);
            case "goals" -> by(Player::goals, desc);
            case "assists" -> by(Player::assists, desc);
            case "g90" -> by(p -> p.per90(p.goals()), desc);
            case "ga90" -> by(Player::contributions90, desc);
            case "baseline" -> by(BASELINE::get, desc);
            case "gap" -> by(Server::gap, desc);
            case "model" -> by(MODEL::get, desc);
            case "mgap", "verdict" -> by(Server::modelGap, desc);
            default -> by(Player::valueEur, desc);         // "value"
        };
        return main.thenComparing(p -> p.name().toLowerCase(Locale.ROOT));
    }

    // ---------- page ----------

    static String page(Map<String, String> params) {
        String q = params.getOrDefault("q", "").trim();
        String club = params.getOrDefault("club", "");
        String pos = params.getOrDefault("pos", "");
        String role = params.getOrDefault("role", "");
        int minMinutes = 0;
        try { minMinutes = Math.max(0, Math.min(10000, Integer.parseInt(params.getOrDefault("min", "0").trim()))); }
        catch (NumberFormatException ignored) { }
        String sort = params.getOrDefault("sort", "value");
        boolean desc = !params.getOrDefault("dir", "desc").equals("asc");

        final int minM = minMinutes;
        List<Player> shown = PLAYERS.stream()
                .filter(p -> p.name().toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT)))
                .filter(p -> club.isEmpty() || p.club().equals(club))
                .filter(p -> pos.isEmpty() || p.position().equals(pos))
                .filter(p -> role.isEmpty() || role.equals(ROLE_OF.get(p.sub())))
                .filter(p -> p.minutes() >= minM)
                .sorted(comparator(sort, desc))
                .toList();

        StringBuilder h = new StringBuilder();
        h.append("<h2>Players</h2>");
        h.append("<details class=\"coverage\"><summary><strong>Data coverage and method</strong> (click to open)</summary><ul>")
         .append("<li>Premier League 2025/26: ").append(PLAYERS.stream().map(Player::club).distinct().count())
         .append(" clubs, ").append(PLAYERS.size()).append(" players (everyone who played at least one league match).</li>")
         .append("<li>Match stats: Premier League matches from 1 Aug 2025 to 30 Jun 2026, as far as the dataset has them.</li>")
         .append("<li>Market values: latest estimate on or before 30 Jun 2026 (newest in this data: ")
         .append(esc(newestValueDate.isEmpty() ? "N/A" : newestValueDate)).append("). Ages as of 30 Jun 2026.</li>")
         .append("<li>Market values are Transfermarkt estimates, not transfer fees or salaries. ")
         .append("Source: Transfermarkt via dcaribou/transfermarkt-datasets, for personal study.</li>")
         .append("<li>Club badges are one plain shield shape in each club's colours with a three-letter code. They are not the clubs' real crests.</li>")
         .append("<li>Baseline = median value of players with the same position and age group, leaving the player out. ")
         .append("It only knows position and age, so it is a benchmark for later models, not a verdict. Gap = (baseline - value) / value. ")
         .append("Baseline ").append(esc(baselineNote)).append(" (same season, not a forecast).</li>")
         .append("<li>Model = linear regression on ln(value) using age, age squared, goals/90, assists/90, minutes and position. ")
         .append("Only players with at least 450 minutes get an estimate. Estimates are out-of-sample (5-fold cross-validation): ")
         .append(esc(modelNote)).append(".</li>")
         .append("<li>Verdict: Undervalued? / Overvalued? means the model is 15% or more above / below the reported value ")
         .append("(only for values of €5m or more). It is a candidate to investigate, not a verdict: the model does not know club, fame, ")
         .append("contract, injuries or playing style, and uses one season of data.</li>")
         .append("</ul></details>");
        if (!loadMessage.isEmpty()) h.append("<p class=\"warn\" role=\"alert\">").append(esc(loadMessage)).append("</p>");

        // filters
        h.append("<form method=\"get\" class=\"filters\">")
         .append("<input name=\"q\" value=\"").append(esc(q)).append("\" placeholder=\"Player name\" aria-label=\"Player name\">")
         .append("<select name=\"club\" aria-label=\"Club\"><option value=\"\">All clubs</option>");
        for (String c : new TreeSet<>(PLAYERS.stream().map(Player::club).toList()))
            h.append("<option").append(c.equals(club) ? " selected" : "").append(">").append(esc(c)).append("</option>");
        h.append("</select><select name=\"pos\" aria-label=\"Position\"><option value=\"\">All positions</option>");
        for (String p : List.of("GK", "DF", "MF", "FW"))
            h.append("<option").append(p.equals(pos) ? " selected" : "").append(">").append(p).append("</option>");
        h.append("</select><select name=\"role\" aria-label=\"Detailed position\"><option value=\"\">All detailed positions</option>");
        for (String r : ROLES)
            h.append("<option value=\"").append(r).append("\"").append(r.equals(role) ? " selected" : "").append(">")
             .append(r).append("</option>");
        h.append("</select><label>Min minutes <input name=\"min\" type=\"number\" min=\"0\" step=\"90\" value=\"")
         .append(minMinutes).append("\"></label>")
         .append("<input type=\"hidden\" name=\"sort\" value=\"").append(esc(sort)).append("\">")
         .append("<input type=\"hidden\" name=\"dir\" value=\"").append(desc ? "desc" : "asc").append("\">")
         .append("<button>Search</button> <a href=\"/players\">Reset</a></form>");
        h.append("<p class=\"muted\"><strong>How to read the % columns:</strong> + means the estimate is higher than the reported value ")
         .append("(the player may be cheap for what he does); &minus; means the reported value is higher than the estimate. ")
         .append("It compares price with an estimate. It is not a rating of how good the player is.</p>");
        h.append("<p class=\"muted\">Showing ").append(shown.size()).append(" of ").append(PLAYERS.size())
         .append(" players. Per-90 numbers from few minutes are unreliable; try Min minutes 450 or more.</p>");

        // table
        Map<String, String> base = new LinkedHashMap<>();
        base.put("q", q); base.put("club", club); base.put("pos", pos); base.put("role", role);
        base.put("min", minMinutes == 0 ? "" : String.valueOf(minMinutes));
        h.append("<div class=\"scroll\"><table><thead><tr>");
        String[][] cols = {{"name", "Player"}, {"club", "Club"}, {"pos", "Pos"}, {"role", "Role"}, {"age", "Age"},
                {"minutes", "Minutes"}, {"goals", "Goals"}, {"assists", "Assists"},
                {"g90", "Goals/90"}, {"ga90", "G+A/90"}, {"value", "Value"},
                {"baseline", "Baseline"}, {"gap", "Baseline vs value"},
                {"model", "Model"}, {"mgap", "Model vs value"}, {"verdict", "Verdict"}};
        for (String[] c : cols) {
            boolean current = c[0].equals(sort);
            Map<String, String> link = new LinkedHashMap<>(base);
            link.put("sort", c[0]);
            link.put("dir", current && desc ? "asc" : "desc");
            h.append("<th").append(c[0].equals("role") ? " class=\"l\"" : "").append(current ? " aria-sort=\"" + (desc ? "descending" : "ascending") + "\"" : "")
             .append(" title=\"").append(esc(tip(c[0]))).append("\"><a href=\"").append(esc(qs(link))).append("\">").append(c[1])
             .append(current ? (desc ? " ▼" : " ▲") : "").append("</a></th>");
        }
        h.append("</tr></thead><tbody>");
        for (Player p : shown) {
            h.append("<tr><td><a href=\"/player?i=").append(INDEX.get(p)).append("\">").append(esc(p.name())).append("</a>");
            h.append("</td><td>").append(clubCell(p.club())).append("</td><td>").append(esc(p.position().isEmpty() ? "N/A" : p.position()))
             .append("</td><td title=\"").append(esc(p.sub().isEmpty() ? "No detailed position in the data" : p.sub())).append("\">")
             .append(ROLE_OF.getOrDefault(p.sub(), "N/A"))
             .append("</td><td class=\"n\">").append(p.age() == null ? "N/A" : p.age())
             .append("</td><td class=\"n\">").append(p.minutes()).append("</td><td class=\"n\">").append(p.goals())
             .append("</td><td class=\"n\">").append(p.assists())
             .append("</td><td class=\"n\">").append(two(p.per90(p.goals())))
             .append("</td><td class=\"n\">").append(two(p.contributions90()))
             .append("</td><td class=\"n\">").append(money(p.valueEur()))
             .append("</td><td class=\"n\">").append(money(BASELINE.get(p)))
             .append("</td>").append(gapCell(p))
             .append("<td class=\"n\">").append(money(MODEL.get(p))).append("</td>")
             .append(modelGapCell(p)).append(verdictCell(p)).append("</tr>");
        }
        h.append("</tbody></table></div>");
        return shell("Players", "players", h.toString());
    }

    // ---------- player page and chart ----------

    static final int MIN_MINUTES = 450;     // same limit as Model.java

    /** The top bar: brand on the left, tabs on the right. active = the tab that is open. */
    static String topBar(String active) {
        String[][] tabs = {{"home", "/", "Home"}, {"players", "/players", "Players"},
                {"squad", "/squad", "Squad builder"}, {"chart", "/chart", "Chart"}};
        StringBuilder b = new StringBuilder("<header class=\"bar\"><div class=\"bar-in\"><a class=\"brand\" href=\"/\">")
                .append("<span class=\"mark\">PQ</span>PitchQuant</a><nav class=\"tabs\" aria-label=\"Main\">");
        for (String[] t : tabs)
            b.append("<a href=\"").append(t[1]).append("\"").append(t[0].equals(active) ? " aria-current=\"page\"" : "")
             .append(">").append(t[2]).append("</a>");
        return b.append("</nav></div></header>").toString();
    }

    static String shell(String title, String active, String body) {
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                + "<title>" + esc(title) + " - PitchQuant</title><style>" + CSS + "</style></head><body>"
                + topBar(active) + "<main>" + body + "</main>"
                + "<footer class=\"foot\">PitchQuant is an independent study project. It is not affiliated with, endorsed by or connected to the Premier League or any club. "
                + "Club names are used only to say which club a player plays for. Club badges are original placeholders, not the clubs' crests. "
                + "Match stats and market values come from Transfermarkt through the dcaribou/transfermarkt-datasets compilation; "
                + "market values are Transfermarkt estimates. Not investment, betting or transfer advice.</footer></body></html>";
    }

    /** Our own small picture for the first page: a scatter plot with the "model = value" line. Not a real logo. */
    static final String HERO_ART = "<svg class=\"hero-art\" viewBox=\"0 0 220 150\" aria-hidden=\"true\">"
            + "<line x1=\"14\" y1=\"136\" x2=\"210\" y2=\"136\" stroke=\"#BBAAD6\" stroke-width=\"1.5\"/><line x1=\"14\" y1=\"136\" x2=\"14\" y2=\"10\" stroke=\"#BBAAD6\" stroke-width=\"1.5\"/>"
            + "<line x1=\"20\" y1=\"130\" x2=\"206\" y2=\"16\" stroke=\"#BBAAD6\" stroke-width=\"1.5\" stroke-dasharray=\"6 4\"/>"
            + "<g fill=\"#BBAAD6\"><circle cx=\"50\" cy=\"104\" r=\"5\"/><circle cx=\"84\" cy=\"88\" r=\"5\"/><circle cx=\"112\" cy=\"76\" r=\"5\"/><circle cx=\"150\" cy=\"52\" r=\"5\"/></g>"
            + "<g fill=\"#4ADE80\"><path d=\"M70 70 l6 -11 l6 11z\"/><path d=\"M126 48 l6 -11 l6 11z\"/><path d=\"M168 30 l6 -11 l6 11z\"/></g>"
            + "<g fill=\"#FBBF24\"><path d=\"M96 110 l6 11 l6 -11z\"/><path d=\"M150 96 l6 11 l6 -11z\"/><path d=\"M184 78 l6 11 l6 -11z\"/></g></svg>";

    /** The first page: what PitchQuant is, the live numbers, and where to go. */
    static String homePage() {
        long clubs = PLAYERS.stream().map(Player::club).distinct().count();
        StringBuilder h = new StringBuilder();
        h.append("<section class=\"hero\"><div><p class=\"eyebrow\">Premier League ").append(SEASON).append("</p>")
         .append("<h1>PitchQuant</h1>")
         .append("<p class=\"lead\">Quantitative football valuation and squad optimization. See what the market says a player is worth, ")
         .append("what a simple and honest model says, and build the best eleven for a budget.</p>")
         .append("<p class=\"cta\"><a class=\"btn\" href=\"/players\">Browse players</a>")
         .append("<a class=\"btn ghost\" href=\"/squad\">Build a squad</a></p></div>")
         .append(HERO_ART).append("</section>");
        if (!loadMessage.isEmpty()) h.append("<p class=\"warn\" role=\"alert\">").append(esc(loadMessage)).append("</p>");
        h.append("<div class=\"cards\">")
         .append(card("Players", String.valueOf(PLAYERS.size())))
         .append(card("Clubs", String.valueOf(clubs)))
         .append(card("With a model estimate", String.valueOf(MODEL.size())));
        if (!MODEL.isEmpty())
            h.append(card("Typical model error", String.format(Locale.US, "€%.1fm", modelMedianError)));
        h.append("</div>");
        h.append("<h2>Explore</h2><div class=\"tiles\">")
         .append("<a class=\"tile\" href=\"/players\"><b>Players</b><span>Search, filter and sort every player. Compare reported value, baseline and model estimate.</span><i>Open &rarr;</i></a>")
         .append("<a class=\"tile\" href=\"/squad\"><b>Squad builder</b><span>Pick a budget and a formation. The best eleven by model estimate appears on a pitch, role by role.</span><i>Open &rarr;</i></a>")
         .append("<a class=\"tile\" href=\"/chart\"><b>Chart</b><span>Every player as one mark: reported value against model estimate. Hover for details.</span><i>Open &rarr;</i></a>")
         .append("</div>");
        h.append("<h2>How it works</h2><ol class=\"steps\">")
         .append("<li><b>Data.</b> Transfermarkt market values and Premier League match stats for one season.</li>")
         .append("<li><b>Model.</b> A regression on ln(value) using age, goals/90, assists/90, minutes and position. ")
         .append("Each estimate comes from a model that never saw that player (5-fold cross-validation).</li>")
         .append("<li><b>Decisions.</b> The squad builder finds the exact best eleven whose total reported value fits the budget, ")
         .append("using each player's detailed role.</li></ol>");
        h.append("<section class=\"coverage\"><strong>Read this first</strong><ul>")
         .append("<li>The model estimate is not a quality score. It is what age, goals, assists and minutes would be worth.</li>")
         .append("<li>A gap between value and estimate is a question to investigate, not proof that a player is mispriced.</li>")
         .append("<li>One season of data. Market values are Transfermarkt estimates, not transfer fees or salaries.</li>")
         .append("<li>An independent study project, not affiliated with the Premier League or any club. Club badges are a plain shield in each club's colours, not real crests.</li>")
         .append("</ul></section>");
        return shell("Home", "home", h.toString());
    }

    static Player playerById(String text) {
        try {
            int i = Integer.parseInt(text == null ? "" : text.trim());
            return i >= 0 && i < PLAYERS.size() ? PLAYERS.get(i) : null;
        } catch (NumberFormatException e) { return null; }
    }

    /** How different two players are: age, goals/90, assists/90 and minutes, each divided by
     *  a typical spread so no single number dominates. 0 = identical profile. */
    static double distance(Player a, Player b) {
        double dAge = (a.age() - b.age()) / 3.0;
        double dGoals = (a.per90(a.goals()) - b.per90(b.goals())) / 0.25;
        double dAssists = (a.per90(a.assists()) - b.per90(b.assists())) / 0.15;
        double dMinutes = (a.minutes() - b.minutes()) / 800.0;
        return Math.sqrt(dAge * dAge + dGoals * dGoals + dAssists * dAssists + dMinutes * dMinutes);
    }

    /** The players with the closest profile in the same position. */
    static List<Player> similar(Player p, int count) {
        if (p.age() == null || p.minutes() < MIN_MINUTES || p.position().isEmpty()) return List.of();
        return PLAYERS.stream()
                .filter(o -> o != p && o.position().equals(p.position()) && o.age() != null
                        && o.minutes() >= MIN_MINUTES && o.valueEur() != null)
                .sorted(Comparator.comparingDouble((Player o) -> distance(p, o)))
                .limit(count).toList();
    }

    static String card(String label, String value) {
        return "<div class=\"card\"><span>" + label + "</span><b>" + value + "</b></div>";
    }

    static String playerPage(Player p) {
        StringBuilder h = new StringBuilder();
        h.append("<h2>").append(esc(p.name())).append("</h2><p class=\"muted\">")
         .append(clubCell(p.club())).append(" &middot; ").append(esc(p.position().isEmpty() ? "N/A" : p.position()))
         .append(p.sub().isEmpty() ? "" : " (" + esc(p.sub()) + ")")
         .append(" &middot; age ").append(p.age() == null ? "N/A" : p.age());
        if (p.url().startsWith("https://"))
            h.append(" &middot; <a href=\"").append(esc(p.url())).append("\" rel=\"noopener noreferrer\">Transfermarkt profile</a>");
        h.append("</p><div class=\"cards\">")
         .append(card("Reported value", money(p.valueEur())))
         .append(card("Baseline", money(BASELINE.get(p))))
         .append(card("Model estimate", money(MODEL.get(p))))
         .append(card("Model vs value", modelGap(p) == null ? "N/A" : String.format(Locale.US, "%+.0f%%", modelGap(p))))
         .append("</div><p class=\"muted\">Minutes ").append(p.minutes()).append(" &middot; goals ").append(p.goals())
         .append(" &middot; assists ").append(p.assists()).append(" &middot; goals/90 ").append(two(p.per90(p.goals())))
         .append(" &middot; assists/90 ").append(two(p.per90(p.assists()))).append("</p>");

        String verdict = verdictKey(p);
        h.append("<section class=\"coverage\"><strong>What the model says</strong><p>");
        if (MODEL.get(p) == null) {
            h.append("No model estimate: the model only covers players with at least ").append(MIN_MINUTES)
             .append(" minutes, and the estimate file must be up to date (run java Model.java).");
        } else {
            h.append(String.format(Locale.US, "The model estimates %s against a reported %s (%+.0f%%). ",
                    money(MODEL.get(p)), money(p.valueEur()), modelGap(p)));
            h.append(switch (verdict) {
                case "under" -> "That is 15% or more above the reported value, so he is a candidate to look at as possibly undervalued. ";
                case "over" -> "That is 15% or more below the reported value, so he is a candidate to look at as possibly overvalued. ";
                case "fair" -> "That is within 15% of the reported value. ";
                default -> "The reported value is below €5m, so no verdict is given: small values make percentages jump. ";
            });
            h.append("The model knows only age, position, goals, assists and minutes. It does not know the club, fame, ")
             .append("contract, injuries or playing style, so a gap is a question to investigate, not proof of a mispricing. ")
             .append(String.format(Locale.US, "The typical error is about €%.0fm, so small gaps mean little.", modelMedianError));
        }
        h.append("</p></section>");

        List<Player> sim = similar(p, 5);
        h.append("<h3>Similar players</h3>");
        if (sim.isEmpty()) {
            h.append("<p class=\"muted\">Needs at least ").append(MIN_MINUTES).append(" minutes and a known age.</p>");
        } else {
            h.append("<p class=\"muted\">Closest profile in the same position by age, goals/90, assists/90 and minutes ")
             .append("(a simple distance, not the regression). Compare their reported values with this player's.</p>")
             .append("<div class=\"scroll\"><table><thead><tr><th>Player</th><th>Club</th><th>Age</th><th>Minutes</th>")
             .append("<th>Goals/90</th><th>Assists/90</th><th>Value</th><th>Model</th></tr></thead><tbody>");
            List<Long> values = new ArrayList<>();
            for (Player o : sim) {
                values.add(o.valueEur());
                h.append("<tr><td><a href=\"/player?i=").append(INDEX.get(o)).append("\">").append(esc(o.name())).append("</a></td><td>")
                 .append(esc(o.club())).append("</td><td class=\"n\">").append(o.age()).append("</td><td class=\"n\">")
                 .append(o.minutes()).append("</td><td class=\"n\">").append(two(o.per90(o.goals())))
                 .append("</td><td class=\"n\">").append(two(o.per90(o.assists()))).append("</td><td class=\"n\">")
                 .append(money(o.valueEur())).append("</td><td class=\"n\">").append(money(MODEL.get(o))).append("</td></tr>");
            }
            Collections.sort(values);
            h.append("</tbody></table></div><p class=\"muted\">Median value of these ").append(sim.size()).append(" players: ")
             .append(money(values.get(values.size() / 2))).append(".</p>");
        }
        return shell(p.name(), "players", h.toString());
    }

    /** Position on a log axis, 0 to 1. */
    static double logPos(double v, double min, double max) {
        return (Math.log(v) - Math.log(min)) / (Math.log(max) - Math.log(min));
    }

    static String tickLabel(double v) {
        return "€" + (v == Math.floor(v) ? String.valueOf((long) v) : String.valueOf(v)) + "m";
    }

    static String chartPage() {
        List<Player> pts = PLAYERS.stream()
                .filter(p -> MODEL.get(p) != null && p.valueEur() != null && p.valueEur() > 0).toList();
        if (pts.isEmpty())
            return shell("Chart", "chart", "<p class=\"warn\">No model estimates yet. Run: java Model.java</p>");
        double lo = Double.MAX_VALUE, hi = 0;
        for (Player p : pts) {
            double a = p.valueEur() / 1e6, b = MODEL.get(p) / 1e6;
            lo = Math.min(lo, Math.min(a, b));
            hi = Math.max(hi, Math.max(a, b));
        }
        double[] ticks = {0.1, 0.25, 0.5, 1, 2, 5, 10, 20, 50, 100, 200, 500};
        double min = ticks[0], max = ticks[ticks.length - 1];
        for (double t : ticks) if (t <= lo) min = t;
        for (int i = ticks.length - 1; i >= 0; i--) if (ticks[i] >= hi) max = ticks[i];

        final int left = 80, top = 20, size = 560;            // the plot is a square
        StringBuilder svg = new StringBuilder();
        svg.append("<svg class=\"chart\" viewBox=\"0 0 660 640\" role=\"img\" aria-label=\"Scatter plot of reported value against model estimate, ")
           .append(pts.size()).append(" players, both axes logarithmic. Points above the dashed line are valued higher by the model.\">");
        for (double t : ticks) {
            if (t < min || t > max) continue;
            double pos = logPos(t, min, max);
            double x = left + size * pos, y = top + size * (1 - pos);
            svg.append(String.format(Locale.US, "<line class=\"grid\" x1=\"%.1f\" y1=\"%d\" x2=\"%.1f\" y2=\"%d\"/>", x, top, x, top + size))
               .append(String.format(Locale.US, "<line class=\"grid\" x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\"/>", left, y, left + size, y))
               .append(String.format(Locale.US, "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%s</text>", x, top + size + 18, tickLabel(t)))
               .append(String.format(Locale.US, "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\">%s</text>", left - 8, y + 4, tickLabel(t)));
        }
        svg.append(String.format(Locale.US, "<line class=\"diag\" x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\"/>",
                left, top + size, left + size, top))
           .append(String.format(Locale.US, "<text x=\"%d\" y=\"%d\" text-anchor=\"end\">model = reported value</text>",
                left + size - 6, top + 16))
           .append(String.format(Locale.US, "<text x=\"%d\" y=\"%d\" text-anchor=\"middle\">Reported value (log scale)</text>",
                left + size / 2, top + size + 42))
           .append(String.format(Locale.US, "<text transform=\"translate(18 %d) rotate(-90)\" text-anchor=\"middle\">Model estimate (log scale)</text>",
                top + size / 2));

        // draw the plain dots first, so the highlighted players are on top
        for (String layer : new String[]{"na", "fair", "under", "over"}) {
            for (Player p : pts) {
                if (!verdictKey(p).equals(layer)) continue;
                double x = left + size * logPos(p.valueEur() / 1e6, min, max);
                double y = top + size * (1 - logPos(MODEL.get(p) / 1e6, min, max));
                String shape = switch (layer) {
                    case "under" -> String.format(Locale.US, "<polygon class=\"under\" points=\"%.1f,%.1f %.1f,%.1f %.1f,%.1f\"/>",
                            x, y - 6, x - 5.5, y + 4, x + 5.5, y + 4);
                    case "over" -> String.format(Locale.US, "<polygon class=\"over\" points=\"%.1f,%.1f %.1f,%.1f %.1f,%.1f\"/>",
                            x, y + 6, x - 5.5, y - 4, x + 5.5, y - 4);
                    default -> String.format(Locale.US, "<circle class=\"%s\" cx=\"%.1f\" cy=\"%.1f\" r=\"4\"/>", layer, x, y);
                };
                svg.append("<a href=\"/player?i=").append(INDEX.get(p)).append("\"><title>")
                   .append(esc(p.name())).append(", ").append(esc(p.club())).append(": reported ").append(money(p.valueEur()))
                   .append(", model ").append(money(MODEL.get(p)))
                   .append(String.format(Locale.US, " (%+.0f%%)", modelGap(p))).append("</title>")
                   .append(shape)
                   .append(String.format(Locale.US, "<circle class=\"hit\" cx=\"%.1f\" cy=\"%.1f\" r=\"9\"/>", x, y))
                   .append("</a>");
            }
        }
        svg.append("</svg>");

        StringBuilder h = new StringBuilder();
        h.append("<h2>Reported value vs model estimate</h2>")
         .append("<p class=\"muted\">Each mark is one Premier League 2025/26 player with at least ").append(MIN_MINUTES)
         .append(" minutes (").append(pts.size()).append(" players). Both axes are logarithmic: each gridline is roughly double the previous. ")
         .append("Marks above the dashed line are players the model values higher than Transfermarkt does. ")
         .append("Hover for details, click to open the player.</p>")
         .append("<div class=\"legend\">")
         .append("<span><svg width=\"14\" height=\"14\" viewBox=\"-7 -7 14 14\"><polygon class=\"under\" points=\"0,-6 -5.5,4 5.5,4\"/></svg> Undervalued? (model 15% or more above value)</span>")
         .append("<span><svg width=\"14\" height=\"14\" viewBox=\"-7 -7 14 14\"><polygon class=\"over\" points=\"0,6 -5.5,-4 5.5,-4\"/></svg> Overvalued? (15% or more below)</span>")
         .append("<span><svg width=\"14\" height=\"14\" viewBox=\"-7 -7 14 14\"><circle class=\"fair\" r=\"4\"/></svg> Fair</span>")
         .append("<span><svg width=\"14\" height=\"14\" viewBox=\"-7 -7 14 14\"><circle class=\"na\" r=\"4\"/></svg> Value under €5m: no verdict</span>")
         .append("</div>").append(svg)
         .append("<p class=\"muted\">The numbers behind this chart are in the <a href=\"/players\">player table</a>. ")
         .append(String.format(Locale.US, "Estimates are out-of-sample (5-fold cross-validation); the typical error is about €%.0fm. ", modelMedianError))
         .append("The model does not know club, fame, contract or injuries.</p>");
        return shell("Chart", "chart", h.toString());
    }

    // ---------- squad builder ----------
    // The same method as Squad.java (kept in this file because "java Server.java" runs one file).
    // Best squad = highest total model estimate whose total reported value fits the budget.

    static final int MAX_BUDGET = 1500;      // EUR millions
    /** The ten roles. Every starting spot on the pitch needs a player of exactly that role. */
    static final List<String> ROLES = List.of("GK", "CB", "LB", "RB", "DM", "CM", "AM", "LW", "RW", "ST");

    /** Transfermarkt's detailed position -> role. Left/Right Midfield count as wingers, Second Striker as striker. */
    static final Map<String, String> ROLE_OF = Map.ofEntries(
            Map.entry("Goalkeeper", "GK"), Map.entry("Centre-Back", "CB"), Map.entry("Left-Back", "LB"),
            Map.entry("Right-Back", "RB"), Map.entry("Defensive Midfield", "DM"), Map.entry("Central Midfield", "CM"),
            Map.entry("Attacking Midfield", "AM"), Map.entry("Left Midfield", "LW"), Map.entry("Right Midfield", "RW"),
            Map.entry("Left Winger", "LW"), Map.entry("Right Winger", "RW"), Map.entry("Second Striker", "ST"),
            Map.entry("Centre-Forward", "ST"));

    /** Line colour on the pitch: goalkeeper, defender, midfielder or forward. */
    static String groupOf(String role) {
        return switch (role) {
            case "GK" -> "GK";
            case "CB", "LB", "RB" -> "DF";
            case "DM", "CM", "AM" -> "MF";
            default -> "FW";
        };
    }

    /** One starting spot. x: 0 = left, 100 = right. y: 0 = opponent goal line, 100 = own goal line. */
    record Slot(String role, double x, double y, int number) {}
    static Slot s(String role, double x, double y, int number) { return new Slot(role, x, y, number); }

    /** Formation name -> its eleven spots. Spots of the same role are listed from left to right. */
    static final Map<String, List<Slot>> LAYOUT = new LinkedHashMap<>();
    static void formation(String name, Slot... spots) {
        List<Slot> all = new ArrayList<>();
        all.add(s("GK", 50, 90, 1));
        all.addAll(Arrays.asList(spots));
        LAYOUT.put(name, List.copyOf(all));
    }
    static {
        formation("4-2-3-1", s("LB", 14, 72, 3), s("CB", 38, 72, 5), s("CB", 62, 72, 4), s("RB", 86, 72, 2),
                s("DM", 34, 58, 6), s("DM", 66, 58, 8),
                s("LW", 16, 38, 11), s("AM", 50, 38, 10), s("RW", 84, 38, 7), s("ST", 50, 16, 9));
        formation("4-3-3", s("LB", 14, 72, 3), s("CB", 38, 72, 5), s("CB", 62, 72, 4), s("RB", 86, 72, 2),
                s("CM", 26, 48, 8), s("DM", 50, 58, 6), s("CM", 74, 48, 10),
                s("LW", 18, 22, 11), s("ST", 50, 20, 9), s("RW", 82, 22, 7));
        formation("3-5-2", s("CB", 22, 72, 15), s("CB", 50, 72, 4), s("CB", 78, 72, 5),
                s("LB", 8, 50, 3), s("CM", 30, 50, 8), s("DM", 50, 56, 6), s("CM", 70, 50, 10), s("RB", 92, 50, 2),
                s("ST", 36, 22, 9), s("ST", 64, 22, 19));
        formation("4-4-2", s("LB", 14, 72, 3), s("CB", 38, 72, 5), s("CB", 62, 72, 4), s("RB", 86, 72, 2),
                s("LW", 12, 50, 11), s("CM", 38, 50, 6), s("CM", 62, 50, 8), s("RW", 88, 50, 7),
                s("ST", 38, 22, 10), s("ST", 62, 22, 9));
        formation("3-4-2-1", s("CB", 22, 72, 15), s("CB", 50, 72, 4), s("CB", 78, 72, 5),
                s("LB", 12, 54, 3), s("CM", 38, 54, 6), s("CM", 62, 54, 8), s("RB", 88, 54, 2),
                s("AM", 34, 36, 10), s("AM", 66, 36, 14), s("ST", 50, 16, 9));
        formation("4-5-1", s("LB", 14, 72, 3), s("CB", 38, 72, 5), s("CB", 62, 72, 4), s("RB", 86, 72, 2),
                s("LW", 10, 48, 11), s("CM", 30, 48, 8), s("DM", 50, 54, 6), s("CM", 70, 48, 10), s("RW", 90, 48, 7),
                s("ST", 50, 18, 9));
    }
    static final List<String> FORMATIONS = List.copyOf(LAYOUT.keySet());

    /** A player who can be picked: price rounded UP to whole millions, and his model estimate. */
    record Cand(Player player, String role, int cost, double est) {}
    record Tier(String key, String label, int budget, List<String> clubs) {}

    static List<Cand> candidates = null;
    static Map<String, Tier> tierMap = null;
    static final Map<String, List<Cand>> SQUAD_CACHE = new HashMap<>();

    static List<Cand> cands() {
        if (candidates == null) {
            List<Cand> list = new ArrayList<>();
            for (Player p : PLAYERS) {
                Long model = MODEL.get(p);
                if (model == null || p.valueEur() == null || p.valueEur() <= 0 || p.position().isEmpty()) continue;
                list.add(new Cand(p, ROLE_OF.get(p.sub()), Math.max(1, (int) Math.ceil(p.valueEur() / 1e6)), model / 1e6));
            }
            candidates = list;
        }
        return candidates;
    }

    static final List<Integer> MINUTE_CHOICES = List.of(450, 900, 1500, 2000);

    /** Players who can be picked: at least minMinutes in the league and a known detailed position. */
    static List<Cand> pool(int minMinutes) {
        return cands().stream().filter(c -> c.role() != null && c.player().minutes() >= minMinutes).toList();
    }

    /** Budget levels from the data: per club, the value of its 11 most valuable regulars. */
    static Map<String, Tier> tiers() {
        if (tierMap != null) return tierMap;
        Map<String, List<Long>> byClub = new HashMap<>();
        for (Cand c : cands()) byClub.computeIfAbsent(c.player().club(), k -> new ArrayList<>()).add(c.player().valueEur());
        List<Map.Entry<String, Double>> xi = new ArrayList<>();
        for (Map.Entry<String, List<Long>> e : byClub.entrySet()) {
            if (e.getValue().size() < 11) continue;
            List<Long> values = new ArrayList<>(e.getValue());
            values.sort(Comparator.reverseOrder());
            double sum = 0;
            for (int i = 0; i < 11; i++) sum += values.get(i) / 1e6;
            xi.add(Map.entry(e.getKey(), sum));
        }
        Map<String, Tier> result = new LinkedHashMap<>();
        int n = xi.size();
        if (n >= 6) {
            xi.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
            int edge = (int) Math.round(n * 0.3);
            String[][] names = {{"rich", "Big budget"}, {"mid", "Middle budget"}, {"low", "Small budget"}};
            int[][] ranges = {{0, edge}, {edge, n - edge}, {n - edge, n}};
            for (int t = 0; t < 3; t++) {
                List<Map.Entry<String, Double>> group = xi.subList(ranges[t][0], ranges[t][1]);
                List<Double> values = group.stream().map(Map.Entry::getValue).sorted().toList();
                double median = values.size() % 2 == 1 ? values.get(values.size() / 2)
                        : (values.get(values.size() / 2 - 1) + values.get(values.size() / 2)) / 2;
                result.put(names[t][0], new Tier(names[t][0],
                        names[t][1] + " (" + (t == 0 ? "top " + edge : t == 1 ? "middle " + (n - 2 * edge) : "bottom " + edge) + " clubs)",
                        (int) Math.max(1, Math.min(MAX_BUDGET, Math.round(median))),
                        group.stream().map(Map.Entry::getKey).toList()));
            }
        }
        tierMap = result;
        return result;
    }

    /** Players needed per role, in the order of ROLES, counted from the pitch layout. */
    static int[] parseFormation(String text) {
        List<Slot> spots = LAYOUT.get(text);
        if (spots == null) return null;
        int[] slots = new int[ROLES.size()];
        for (Slot spot : spots) slots[ROLES.indexOf(spot.role())]++;
        return slots;
    }

    /** A chosen player on a spot of the pitch, with a suggested shirt number. x, y in 0..100. */
    record Placed(Cand cand, int number, double x, double y) {}

    /** Puts each chosen player on a spot of his own role. Two players of the same role: alphabetical, left to right. */
    static List<Placed> place(List<Cand> squad, String formation) {
        Map<String, List<Cand>> byRole = new HashMap<>();
        for (Cand c : squad) byRole.computeIfAbsent(c.role(), k -> new ArrayList<>()).add(c);
        for (List<Cand> list : byRole.values())
            list.sort(Comparator.comparing((Cand c) -> c.player().name().toLowerCase(Locale.ROOT)));
        List<Slot> spots = LAYOUT.get(formation);
        List<Placed> placed = new ArrayList<>();
        for (Slot spot : spots) {
            int k = 0;                                   // how many spots of this role are further left
            for (Slot other : spots) if (other.role().equals(spot.role()) && other.x() < spot.x()) k++;
            placed.add(new Placed(byRole.get(spot.role()).get(k), spot.number(), spot.x(), spot.y()));
        }
        return placed;
    }

    static String lastName(String name) {
        String last = name.substring(name.lastIndexOf(' ') + 1);
        return last.length() <= 12 ? last : last.substring(0, 11) + ".";
    }

    /** The pitch as an SVG picture. Attack is up. */
    static String pitchSvg(List<Placed> placed) {
        StringBuilder svg = new StringBuilder();
        svg.append("<svg class=\"pitch\" viewBox=\"0 0 420 590\" role=\"img\" aria-label=\"Formation: the eleven chosen players on a pitch, attack upwards. The table below lists the same players.\">")
           .append("<text x=\"210\" y=\"17\" text-anchor=\"middle\">Attack &uarr;</text>")
           .append("<rect class=\"field\" x=\"20\" y=\"28\" width=\"380\" height=\"540\"/>")
           .append("<line class=\"mark\" x1=\"20\" y1=\"298\" x2=\"400\" y2=\"298\"/>")
           .append("<circle class=\"mark\" cx=\"210\" cy=\"298\" r=\"46\"/>")
           .append("<rect class=\"mark\" x=\"115\" y=\"28\" width=\"190\" height=\"88\"/><rect class=\"mark\" x=\"165\" y=\"28\" width=\"90\" height=\"36\"/>")
           .append("<rect class=\"mark\" x=\"115\" y=\"480\" width=\"190\" height=\"88\"/><rect class=\"mark\" x=\"165\" y=\"532\" width=\"90\" height=\"36\"/>");
        for (Placed pl : placed) {
            Player p = pl.cand().player();
            String role = pl.cand().role();
            double px = 20 + 3.8 * pl.x(), py = 28 + 5.4 * pl.y();
            svg.append("<a href=\"/player?i=").append(INDEX.get(p)).append("\"><title>").append(esc(p.name())).append(", ")
               .append(esc(p.club())).append(" (").append(role).append(", ").append(pl.number()).append("): value ")
               .append(money(p.valueEur())).append(", model ").append(eurM(pl.cand().est())).append("</title>")
               .append(String.format(Locale.US, "<circle class=\"dot %s\" cx=\"%.1f\" cy=\"%.1f\" r=\"17\"/>", groupOf(role), px, py))
               .append(String.format(Locale.US, "<text class=\"num\" x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\">%d</text>", px, py + 5, pl.number()))
               .append(badge(p.club(), String.format(Locale.US, "x=\"%.1f\" y=\"%.1f\" width=\"18\" height=\"22\"", px + 8, py - 29)))
               .append(String.format(Locale.US, "<text class=\"nm\" x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\">%s</text>", px, py + 33, esc(lastName(p.name()))))
               .append(String.format(Locale.US, "<text class=\"rl\" x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\">%s</text>", px, py + 45, role))
               .append("</a>");
        }
        return svg.append("</svg>").toString();
    }

    /** Best choice of exactly k players of one position for every budget from 0 to B. */
    static class Choice {
        final List<Cand> items;
        final int k;
        final double[] best;                 // best[c]: highest total estimate with total cost at most c
        final boolean[][][] take;            // take[item][j][c]: did this player improve f[j][c]?

        Choice(List<Cand> items, int k, int budget) {
            this.items = items;
            this.k = k;
            double[][] f = new double[k + 1][budget + 1];
            for (int j = 1; j <= k; j++) Arrays.fill(f[j], Double.NEGATIVE_INFINITY);
            take = new boolean[items.size()][k + 1][budget + 1];
            for (int i = 0; i < items.size(); i++) {
                int cost = items.get(i).cost();
                double value = items.get(i).est();
                for (int j = k; j >= 1; j--) {        // downwards: each player is used at most once
                    for (int c = budget; c >= cost; c--) {
                        double before = f[j - 1][c - cost];
                        if (before != Double.NEGATIVE_INFINITY && before + value > f[j][c]) {
                            f[j][c] = before + value;
                            take[i][j][c] = true;
                        }
                    }
                }
            }
            best = f[k];
        }

        List<Cand> pick(int c) {
            List<Cand> chosen = new ArrayList<>();
            int j = k;
            for (int i = items.size() - 1; i >= 0 && j > 0; i--) {
                if (take[i][j][c]) { chosen.add(items.get(i)); c -= items.get(i).cost(); j--; }
            }
            return chosen;
        }
    }

    /** Best squad for a budget (EUR millions) and slots per role (order of ROLES); null if none fits. */
    static List<Cand> solve(int[] slots, int budget, int minMinutes) {
        String key = budget + "|" + Arrays.toString(slots) + "|" + minMinutes;
        if (SQUAD_CACHE.containsKey(key)) return SQUAD_CACHE.get(key);
        List<Cand> all = pool(minMinutes);
        List<Integer> active = new ArrayList<>();              // roles that need at least one player
        for (int r = 0; r < ROLES.size(); r++) if (slots[r] > 0) active.add(r);
        Choice[] choice = new Choice[ROLES.size()];
        for (int r : active) {
            final String role = ROLES.get(r);
            choice[r] = new Choice(all.stream().filter(c -> role.equals(c.role())).toList(), slots[r], budget);
        }
        double[] soFar = choice[active.get(0)].best;
        int[][] split = new int[ROLES.size()][];
        for (int i = 1; i < active.size(); i++) {
            int r = active.get(i);
            double[] next = new double[budget + 1];
            split[r] = new int[budget + 1];
            for (int c = 0; c <= budget; c++) {
                double top = Double.NEGATIVE_INFINITY;
                for (int c1 = 0; c1 <= c; c1++) {
                    double a = soFar[c1], b = choice[r].best[c - c1];
                    if (a == Double.NEGATIVE_INFINITY || b == Double.NEGATIVE_INFINITY) continue;
                    if (a + b > top) { top = a + b; split[r][c] = c1; }
                }
                next[c] = top;
            }
            soFar = next;
        }
        List<Cand> squad = null;
        if (soFar[budget] != Double.NEGATIVE_INFINITY) {
            squad = new ArrayList<>();
            int c = budget;
            for (int i = active.size() - 1; i >= 1; i--) {
                int r = active.get(i);
                int c1 = split[r][c];
                squad.addAll(0, choice[r].pick(c - c1));
                c = c1;
            }
            squad.addAll(0, choice[active.get(0)].pick(c));
        }
        SQUAD_CACHE.put(key, squad);
        return squad;
    }

    static int totalCost(List<Cand> squad) { return squad.stream().mapToInt(Cand::cost).sum(); }
    static double totalEst(List<Cand> squad) { return squad.stream().mapToDouble(Cand::est).sum(); }
    static String eurM(double millions) { return String.format(Locale.US, "€%.1fm", millions); }

    static String squadFlags(Player p) {
        List<String> f = new ArrayList<>();
        if (p.minutes() < 1000) f.add("few minutes");
        if (p.age() != null && p.age() >= 31) f.add("age 31+");
        if (p.age() != null && p.age() <= 20) f.add("age 20 or less");
        return String.join(", ", f);
    }

    static String squadPage(Map<String, String> params) {
        if (cands().size() < 30)
            return shell("Squad builder", "squad", "<p class=\"warn\">Not enough players with a model estimate. Run: java Model.java</p>");
        if (pool(0).size() < 30)
            return shell("Squad builder", "squad", "<p class=\"warn\">The detailed positions (sub_position column) are missing from the data. "
                    + "Run: java BuildCsv.java and then java Model.java</p>");
        Map<String, Tier> tiers = tiers();
        String tier = params.getOrDefault("tier", "mid");
        if (!tier.equals("custom") && !tiers.containsKey(tier)) tier = tiers.containsKey("mid") ? "mid" : "custom";
        String formation = params.getOrDefault("formation", "4-3-3");
        if (!FORMATIONS.contains(formation)) formation = "4-3-3";
        int custom = 300;
        try { custom = Integer.parseInt(params.getOrDefault("budget", "300").trim()); } catch (NumberFormatException ignored) { }
        custom = Math.max(1, Math.min(MAX_BUDGET, custom));
        int budget = tier.equals("custom") ? custom : tiers.get(tier).budget();
        int[] slots = parseFormation(formation);
        int minMinutes = 900;
        try { minMinutes = Integer.parseInt(params.getOrDefault("min", "900").trim()); } catch (NumberFormatException ignored) { }
        if (!MINUTE_CHOICES.contains(minMinutes)) minMinutes = 900;

        StringBuilder h = new StringBuilder();
        h.append("<h2>Squad builder</h2><p class=\"muted\">Picks the starting eleven with the highest total <strong>model estimate</strong> ")
         .append("whose total <strong>reported value</strong> fits the budget. It is a cost-benefit exercise on the model, not a ")
         .append("scouting verdict.</p>");
        h.append("<form method=\"get\" action=\"/squad\" class=\"filters\"><select name=\"tier\" aria-label=\"Budget level\">");
        for (Tier t : tiers.values())
            h.append("<option value=\"").append(t.key()).append("\"").append(t.key().equals(tier) ? " selected" : "").append(">")
             .append(esc(t.label())).append(": €").append(t.budget()).append("m</option>");
        h.append("<option value=\"custom\"").append(tier.equals("custom") ? " selected" : "").append(">Custom budget</option></select>")
         .append("<label>Custom budget (€m) <input name=\"budget\" type=\"number\" min=\"1\" max=\"").append(MAX_BUDGET)
         .append("\" value=\"").append(custom).append("\"></label><select name=\"formation\" aria-label=\"Formation\">");
        for (String f : FORMATIONS)
            h.append("<option").append(f.equals(formation) ? " selected" : "").append(">").append(f).append("</option>");
        h.append("</select><label>Min minutes <select name=\"min\" aria-label=\"Minimum minutes played\">");
        for (int mm : MINUTE_CHOICES)
            h.append("<option value=\"").append(mm).append("\"").append(mm == minMinutes ? " selected" : "").append(">")
             .append(mm).append("</option>");
        h.append("</select></label><button>Build squad</button></form>");
        if (!tier.equals("custom"))
            h.append("<p class=\"muted\">").append(esc(tiers.get(tier).label())).append(": the budget is the median, over these clubs, of the ")
             .append("reported value of each club's 11 most valuable regulars (players with at least ").append(MIN_MINUTES)
             .append(" minutes): ").append(esc(String.join(", ", tiers.get(tier).clubs())))
             .append(". It is a squad value, not a transfer budget.</p>");

        h.append("<p class=\"muted\">Only players with at least ").append(minMinutes).append(" minutes are considered (")
         .append(pool(minMinutes).size()).append(" players). Short spells make goals/90 and assists/90 noisy, and the model rewards them too much.");
        final int minNow = minMinutes;
        long noRole = cands().stream().filter(c -> c.role() == null && c.player().minutes() >= minNow).count();
        if (noRole > 0) h.append(" ").append(noRole).append(" more have no detailed position in the data and are left out.");
        h.append("</p>");
        List<Cand> squad = solve(slots, budget, minMinutes);
        if (squad == null) {
            h.append("<p class=\"warn\" role=\"alert\">No squad fits this budget, formation and minutes limit. Try a larger budget or a lower minutes limit.</p>");
            return shell("Squad builder", "squad", h.toString());
        }
        List<Placed> placed = place(squad, formation);
        h.append("<h3>").append(formation).append("</h3>").append(pitchSvg(placed))
         .append("<p class=\"muted\">Every spot is filled by a player whose Transfermarkt position is that role (LB, CB, RB, DM, CM, AM, LW, RW, ST, GK). ")
         .append("Left and right midfielders count as LW and RW, second strikers as ST. The position is the player's main one on his profile, ")
         .append("not where he played this season, and the data has no wing-back role: wing-back spots are filled by LB and RB. ")
         .append("Two players of the same role (for example two centre-backs) are placed alphabetically. ")
         .append("Shirt numbers are suggestions by role, not the players' real numbers. 4-3-3 and 4-5-1 need the same roles, so they pick the same players and differ only in the picture.</p>");
        h.append("<div class=\"scroll\"><table><thead><tr><th>No. / Role</th><th>Player</th><th>Club</th><th>Age</th><th>Minutes</th>")
         .append("<th>Value</th><th>Model</th><th>Flags</th></tr></thead><tbody>");
        for (Placed pl : placed) {
            Cand c = pl.cand();
            Player p = c.player();
            h.append("<tr><td>").append(pl.number()).append(" &middot; ").append(c.role()).append("</td><td><a href=\"/player?i=").append(INDEX.get(p)).append("\">")
             .append(esc(p.name())).append("</a></td><td>").append(clubCell(p.club())).append("</td><td class=\"n\">").append(p.age())
             .append("</td><td class=\"n\">").append(p.minutes()).append("</td><td class=\"n\">").append(money(p.valueEur()))
             .append("</td><td class=\"n\">").append(eurM(c.est())).append("</td><td class=\"fair\">").append(esc(squadFlags(p)))
             .append("</td></tr>");
        }
        int cost = totalCost(squad);
        double est = totalEst(squad);
        h.append("</tbody></table></div><div class=\"cards\">")
         .append(card("Total cost (rounded up)", eurM(cost) + " of " + eurM(budget)))
         .append(card("Total model estimate", eurM(est)))
         .append(card("Estimate minus cost", String.format(Locale.US, "%+.1fm", est - cost)))
         .append("</div>");

        // comparisons
        h.append("<h3>For comparison</h3><ul class=\"muted\">");
        double priceTotal = 0, priceEst = 0;
        boolean enough = true;
        for (int p = 0; p < ROLES.size(); p++) {
            if (slots[p] == 0) continue;
            final String role = ROLES.get(p);
            List<Cand> list = new ArrayList<>(pool(minMinutes).stream().filter(c -> role.equals(c.role())).toList());
            list.sort(Comparator.comparingLong((Cand c) -> c.player().valueEur()).reversed());
            if (list.size() < slots[p]) { enough = false; break; }
            for (Cand c : list.subList(0, slots[p])) { priceTotal += c.cost(); priceEst += c.est(); }
        }
        if (enough)
            h.append("<li>Most expensive player in every slot: cost ").append(eurM(priceTotal)).append(", model estimate ")
             .append(eurM(priceEst)).append(priceTotal > budget ? " (over the budget)" : "").append("</li>");
        List<Cand> unlimited = solve(slots, MAX_BUDGET, minMinutes);
        if (unlimited != null)
            h.append("<li>Best squad with a €").append(MAX_BUDGET).append("m budget: cost ").append(eurM(totalCost(unlimited)))
             .append(", model estimate ").append(eurM(totalEst(unlimited))).append("</li>");
        h.append("</ul>");

        // risk
        double mean = 0;
        for (Cand c : cands()) mean += Math.log(c.player().valueEur() / (c.est() * 1e6));
        mean /= cands().size();
        double var = 0;
        for (Cand c : cands()) var += Math.pow(Math.log(c.player().valueEur() / (c.est() * 1e6)) - mean, 2);
        double sigma = Math.sqrt(var / (cands().size() - 1));
        Random random = new Random(42);
        int runs = 10_000;
        double[] totals = new double[runs];
        for (int r = 0; r < runs; r++) {
            double sum = 0;
            for (Cand c : squad) sum += c.est() * Math.exp(sigma * random.nextGaussian() - sigma * sigma / 2);
            totals[r] = sum;
        }
        Arrays.sort(totals);
        double biggest = squad.stream().mapToInt(Cand::cost).max().orElse(0);
        long flagged = squad.stream().filter(c -> !squadFlags(c.player()).isEmpty()).count();
        double gap = est - cost;
        h.append("<h3>Risk</h3><ul class=\"muted\">")
         .append(String.format(Locale.US, "<li>Model error for a typical player: sigma %.2f on the log scale (about ±%.0f%%).</li>",
                 sigma, 100 * (Math.exp(sigma) - 1)))
         .append(String.format(Locale.US, "<li>Spread of the squad estimate if the model's errors were random (%,d runs): 5%% %s, 95%% %s.</li>",
                 runs, eurM(totals[(int) (0.05 * runs)]), eurM(totals[(int) (0.95 * runs)])))
         .append(String.format(Locale.US, "<li>Most expensive player is %.0f%% of the cost; %d of %d players have a flag.</li>",
                 100 * biggest / cost, flagged, squad.size()))
         .append("<li>How much of the gap (").append(eurM(gap)).append(") is real? The squad was picked for its big gaps, so part of it is luck:<ul>");
        for (double share : new double[]{1.0, 0.5, 0.25})
            h.append(String.format(Locale.US, "<li>If %.0f%% of the gap is real: worth about %s</li>", share * 100, eurM(cost + share * gap)));
        h.append("</ul></li></ul>")
         .append("<section class=\"coverage\"><strong>Reading this honestly</strong><ul>")
         .append("<li>The model estimate is not quality. It is what age, goals, assists and minutes would be worth. A squad picked for ")
         .append("the biggest gaps tends to pick players the market values low for a reason the model cannot see (club, injury, contract): ")
         .append("the winner's curse.</li>")
         .append("<li>The simulation gives every player the same independent error. Real errors are correlated and larger for stars, ")
         .append("so the true uncertainty is bigger than shown.</li>")
         .append("<li>It ignores chemistry, formation fit and whether clubs would sell. Players come from all 20 clubs.</li>")
         .append("</ul></section>");
        return shell("Squad builder", "squad", h.toString());
    }

    // ---------- small helpers ----------

    static String qs(Map<String, String> params) {
        StringBuilder sb = new StringBuilder("/players?");
        for (Map.Entry<String, String> e : params.entrySet())
            if (!e.getValue().isEmpty())
                sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                  .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).append('&');
        return sb.toString();
    }

    /** Hover text for a column header. */
    static String tip(String key) {
        return switch (key) {
            case "role" -> "Detailed position from Transfermarkt: GK, CB, LB, RB, DM, CM, AM, LW, RW, ST. Hover a value for the full name.";
            case "gap" -> "(baseline - value) / value. + = value is below the baseline for his position and age group.";
            case "mgap" -> "(model - value) / value. + = the model estimates more than the reported value. It is not a rating of the player.";
            case "verdict" -> "Undervalued? = model 15% or more above value. Overvalued? = 15% or more below. Only for values of 5m or more.";
            default -> "Sort by this column";
        };
    }

    static String two(Double x) { return x == null ? "N/A" : String.format(Locale.US, "%.2f", x); }

    static String money(Long eur) {
        if (eur == null) return "N/A";
        return eur >= 1_000_000 ? String.format(Locale.US, "€%.1fm", eur / 1_000_000.0)
                                : String.format(Locale.US, "€%dk", eur / 1000);
    }

    /** Makes text safe to put inside HTML, so a strange name cannot inject code. */
    // ---------- club badges ----------
    // Every club gets the SAME plain shield shape, painted in the club's colours with a three-letter code.
    // It is our own simple design, not the real crest.

    record Look(String key, String code, String c1, String c2) {}
    static final List<Look> LOOKS = List.of(
            new Look("arsenal", "ARS", "#EF0107", "#FFFFFF"), new Look("aston villa", "AVL", "#670E36", "#95BFE5"),
            new Look("bournemouth", "BOU", "#DA291C", "#111111"), new Look("brentford", "BRE", "#E30613", "#FFFFFF"),
            new Look("brighton", "BHA", "#0057B8", "#FFFFFF"), new Look("burnley", "BUR", "#6C1D45", "#99D6EA"),
            new Look("chelsea", "CHE", "#034694", "#FFFFFF"), new Look("crystal palace", "CRY", "#1B458F", "#C4122E"),
            new Look("everton", "EVE", "#003399", "#FFFFFF"), new Look("fulham", "FUL", "#FFFFFF", "#111111"),
            new Look("leeds", "LEE", "#FFFFFF", "#1D428A"), new Look("liverpool", "LIV", "#C8102E", "#FFFFFF"),
            new Look("manchester city", "MCI", "#6CABDD", "#1C2C5B"), new Look("manchester united", "MUN", "#DA291C", "#FBE122"),
            new Look("newcastle", "NEW", "#241F20", "#FFFFFF"), new Look("nottingham", "NFO", "#DD0000", "#FFFFFF"),
            new Look("sunderland", "SUN", "#EB172B", "#FFFFFF"), new Look("tottenham", "TOT", "#FFFFFF", "#132257"),
            new Look("west ham", "WHU", "#7A263A", "#1BB1E7"), new Look("wolverhampton", "WOL", "#FDB913", "#111111"),
            new Look("wolves", "WOL", "#FDB913", "#111111"));

    static Look lookOf(String club) {
        String lower = club.toLowerCase(Locale.ROOT);
        for (Look l : LOOKS) if (lower.contains(l.key())) return l;
        String letters = club.replaceAll("[^A-Za-z]", "").toUpperCase(Locale.ROOT);
        return new Look("", letters.length() >= 3 ? letters.substring(0, 3) : "FC", "#4B3A6B", "#BBAAD6");
    }

    /** Text colour (dark or white) that stays readable on the given #RRGGBB background. */
    static String inkFor(String hex) {
        int r = Integer.parseInt(hex.substring(1, 3), 16), g = Integer.parseInt(hex.substring(3, 5), 16),
            b = Integer.parseInt(hex.substring(5, 7), 16);
        return (0.299 * r + 0.587 * g + 0.114 * b) > 150 ? "#111111" : "#FFFFFF";
    }

    /** A small shield picture. attrs: for example width="20" height="24" or x= y= width= height= inside another svg. */
    static String badge(String club, String attrs) {
        Look l = lookOf(club);
        return "<svg " + attrs + " viewBox=\"0 0 20 24\" aria-hidden=\"true\"><path d=\"M2 2h16v10c0 6-5 9-8 11C7 21 2 18 2 12z\" style=\"fill:"
                + l.c1() + ";stroke:" + l.c2() + ";stroke-width:1.6\"/><text x=\"10\" y=\"14.5\" text-anchor=\"middle\" style=\"fill:"
                + inkFor(l.c1()) + ";font-size:6.5px;font-weight:700\">" + l.code() + "</text></svg>";
    }

    /** Badge + club name, for tables. */
    static String clubCell(String club) {
        return badge(club, "class=\"badge\" width=\"20\" height=\"24\"") + esc(club);
    }

    static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    static final String CSS = """
        :root{--bg:#170B28;--panel:#2A1647;--accent:#4ADE80;--text:#F8FAFC;--muted:#BBAAD6}
        body{margin:0;border-top:5px solid;border-image:linear-gradient(90deg,#4ADE80,#8B3FD9) 1;background:var(--bg);color:var(--text);font:16px/1.5 system-ui,sans-serif}
        .bar{position:sticky;top:0;z-index:10;background:rgba(23,11,40,.88);backdrop-filter:blur(8px);border-bottom:1px solid #3B2760}
        .bar-in{max-width:1100px;margin:auto;padding:10px 16px;display:flex;align-items:center;justify-content:space-between;gap:8px 16px;flex-wrap:wrap}
        .brand{display:flex;align-items:center;gap:10px;color:var(--text);text-decoration:none;font-weight:700;font-size:18px}
        .mark{background:linear-gradient(135deg,#4ADE80,#8B3FD9);color:#170B28;border-radius:8px;padding:2px 7px;font-weight:800;font-size:15px}
        nav.tabs{display:flex;flex-wrap:wrap;gap:4px;margin:0}
        nav.tabs a{color:var(--muted);text-decoration:none;padding:7px 14px;border-radius:999px;font-weight:600}
        nav.tabs a:hover{background:var(--panel);color:var(--text)}
        nav.tabs a[aria-current=page]{background:var(--accent);color:#170B28}
        .hero{display:flex;align-items:center;justify-content:space-between;gap:24px;padding:36px 28px;margin:8px 0 20px;border-radius:14px;
            background:linear-gradient(135deg,#2A1647 0%,#3B1D66 55%,#1F5B48 130%);border:1px solid #3B2760}
        .hero h1{font-size:44px;line-height:1.1;margin:4px 0 12px}
        .eyebrow{margin:0;color:var(--accent);font-weight:700;letter-spacing:.08em;text-transform:uppercase;font-size:13px}
        .lead{font-size:18px;max-width:560px;color:#E4DAF3;margin:0 0 20px}
        .cta{display:flex;flex-wrap:wrap;gap:10px;margin:0}
        .btn{display:inline-block;background:var(--accent);color:#170B28;text-decoration:none;font-weight:700;padding:10px 20px;border-radius:999px}
        .btn.ghost{background:transparent;color:var(--text);border:1px solid var(--muted)}
        .btn:hover{filter:brightness(1.1)}
        .hero-art{width:220px;max-width:30%;height:auto;flex:none}
        .foot{max-width:1100px;margin:24px auto 0;padding:16px;border-top:1px solid #3B2760;color:var(--muted);font-size:13px}
        .tiles{display:grid;grid-template-columns:repeat(auto-fit,minmax(240px,1fr));gap:12px;margin:12px 0 24px}
        .tile{display:flex;flex-direction:column;gap:6px;background:var(--panel);border:1px solid #3B2760;border-radius:12px;padding:16px;text-decoration:none;color:var(--text)}
        .tile:hover{border-color:var(--accent);transform:translateY(-2px)}
        .tile b{font-size:18px} .tile span{color:var(--muted);font-size:15px;flex:1} .tile i{color:var(--accent);font-style:normal;font-weight:600}
        .steps{padding-left:20px;color:var(--muted)} .steps li{margin:8px 0} .steps b{color:var(--text)}
        details.coverage summary{cursor:pointer;color:var(--text)}
        @media (max-width:640px){.hero{flex-direction:column;align-items:flex-start;padding:24px 18px}.hero h1{font-size:34px}.hero-art{max-width:60%}}
        main{max-width:1100px;margin:auto;padding:24px 16px}
        h1{margin:0;color:var(--accent)} a{color:var(--accent)}
        .muted{color:var(--muted)}
        .coverage{background:var(--panel);border-radius:6px;padding:12px 16px;color:var(--muted);font-size:14px}
        .coverage ul{margin:4px 0 0;padding-left:20px}
        td.pos{color:#4ADE80} td.neg{color:#FBBF24} td.fair{color:var(--muted)}
        .warn{background:#3b1d24;color:#FB7185;padding:8px 12px;border-radius:6px}
        .filters{display:flex;flex-wrap:wrap;gap:8px;align-items:center;margin:16px 0}
        input,select,button{font:inherit;padding:8px;background:var(--panel);color:var(--text);border:1px solid var(--muted);border-radius:4px}
        input[type=number]{width:90px}
        button{background:var(--accent);color:var(--bg);border:0;cursor:pointer}
        :focus-visible{outline:2px solid var(--accent);outline-offset:2px}
        .scroll{overflow-x:auto}
        .badge{vertical-align:middle;margin-right:6px}
        table{width:100%;border-collapse:collapse;font-variant-numeric:tabular-nums}
        th,td{padding:8px;text-align:left;border-bottom:1px solid var(--panel);white-space:nowrap}
        th a{color:var(--text);text-decoration:none} td.n,th:nth-child(n+4){text-align:right} th.l{text-align:left}
        nav{margin:4px 0 12px}
        .cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:8px;margin:16px 0}
        .card{background:var(--panel);border-radius:6px;padding:10px 12px}
        .card span{display:block;color:var(--muted);font-size:13px} .card b{font-size:22px}
        .legend{display:flex;flex-wrap:wrap;gap:6px 18px;color:var(--muted);font-size:14px;margin:8px 0}
        .legend svg{vertical-align:middle}
        svg.chart{width:100%;height:auto;max-width:720px}
        svg text{fill:var(--muted);font-size:12px}
        svg .grid{stroke:#3B2760;stroke-width:1}
        svg .diag{stroke:var(--muted);stroke-width:1.5;stroke-dasharray:6 4}
        svg .under{fill:#4ADE80;stroke:#170B28;stroke-width:1}
        svg .over{fill:#FBBF24;stroke:#170B28;stroke-width:1}
        svg .fair{fill:#BBAAD6;stroke:#170B28;stroke-width:1}
        svg .na{fill:#BBAAD6;fill-opacity:.45;stroke:#170B28;stroke-width:1}
        svg .hit{fill:transparent}
        svg.pitch{display:block;width:100%;max-width:460px;height:auto;margin:12px 0}
        svg.pitch .field{fill:#0F2A1D}
        svg.pitch .mark{fill:none;stroke:#2F5D44;stroke-width:1.5}
        svg.pitch .dot{stroke:#170B28;stroke-width:2;fill:#4ADE80}
        svg.pitch .dot.GK{fill:#F8FAFC}
        svg.pitch text.num{fill:#170B28;font-size:15px;font-weight:700}
        svg.pitch text.nm{fill:#F8FAFC;font-size:12px}
        svg.pitch text.rl{fill:#CDBEE6;font-size:10px;letter-spacing:.5px}
        """;
}
