import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Picks the best starting eleven for a budget and a formation, then shows the risk.
 *
 *  What "best" means here: the squad with the highest total MODEL ESTIMATE whose total
 *  REPORTED VALUE (the price) fits the budget. It is a knapsack problem with position slots.
 *  The same optimum a MILP solver would find is found exactly here by dynamic programming.
 *
 *  Run with:  java Squad.java              (budget 300, formation 4-3-3)
 *             java Squad.java 250 4-4-2    (budget in EUR millions, then formation)
 *             java Squad.java rich 4-3-3   (budget level: rich, mid or low)
 *             java Squad.java rich 4-3-3 1500   (only players with at least 1500 minutes; default 900) */
public class Squad {
    static final String SEASON = "2025-26";
    static final int MAX_BUDGET = 1500;        // EUR millions
    static final int SIMULATIONS = 10_000;
    static final long SEED = 42;
    static final String[] POSITIONS = {"GK", "DF", "MF", "FW"};

    record Player(String name, String club, String position, int age, int minutes, long value, double model) {
        /** Price in whole EUR millions, rounded UP so the budget is never exceeded. */
        int cost() { return Math.max(1, (int) Math.ceil(value / 1_000_000.0)); }
        double est() { return model / 1e6; }
    }

    public static void main(String[] args) throws IOException {
        String budgetText = args.length > 0 ? args[0].trim().toLowerCase(Locale.ROOT) : "300";
        String formation = args.length > 1 ? args[1].trim() : "4-3-3";
        int minMinutes = 900;
        if (args.length > 2) {
            try { minMinutes = Integer.parseInt(args[2].trim()); }
            catch (NumberFormatException e) { System.out.println("Minutes must be a number, for example 900."); return; }
        }
        int[] slots = parseFormation(formation);
        if (slots == null) {
            System.out.println("Formation must look like 4-3-3 or 4-2-3-1 (defenders-midfielders-forwards, 10 outfield players).");
            return;
        }
        List<Player> all = load();
        if (all.size() < 30) {
            System.out.println("Not enough players with a model estimate (" + all.size() + "). Run: java Model.java");
            return;
        }

        Map<String, Tier> tiers = tiers(all);            // budget levels use every player
        final int minimum = minMinutes;
        List<Player> pool = all.stream().filter(p -> p.minutes() >= minimum).toList();
        int budget;
        Tier tier = tiers.get(budgetText);
        if (tier != null) {
            budget = tier.budget();
        } else {
            try {
                budget = Integer.parseInt(budgetText);
            } catch (NumberFormatException e) {
                System.out.println("Usage: java Squad.java [budget in EUR millions, or rich / mid / low] [formation like 4-3-3]");
                return;
            }
            if (budget < 1 || budget > MAX_BUDGET) {
                System.out.println("Budget must be between 1 and " + MAX_BUDGET + " (EUR millions).");
                return;
            }
        }

        int count = 0;
        for (int s : slots) count += s;
        System.out.println("PitchQuant squad optimiser, Premier League " + SEASON.replace('-', '/'));
        System.out.println("Formation " + formation + " (1 goalkeeper + " + (count - 1) + " outfield), budget EUR " + budget + "m");
        System.out.println("Players available: " + pool.size() + " (at least " + minMinutes + " minutes, model estimate known)");
        if (tier != null) {
            System.out.println(tier.label() + ": budget = median value of the 11 most valuable regulars of these clubs");
            System.out.println("  " + String.join(", ", tier.clubs()));
        }
        System.out.println("Best = highest total model estimate whose total reported value fits the budget.");
        System.out.println();

        List<Player> squad = solve(pool, slots, budget);
        if (squad == null) {
            System.out.println("No squad fits this budget and formation. Try a larger budget.");
            return;
        }
        printSquad("Optimised squad", squad, budget);

        // ---- benchmarks ----
        System.out.println();
        System.out.println("For comparison");
        List<Player> expensive = mostExpensive(pool, slots);
        if (expensive != null)
            System.out.printf(Locale.US, "  Most expensive player in every slot: cost %s, model estimate %s%s%n",
                    m(totalCost(expensive)), m(totalEst(expensive)),
                    totalCost(expensive) > budget ? "  (over the budget)" : "");
        List<Player> unlimited = solve(pool, slots, MAX_BUDGET);
        if (unlimited != null)
            System.out.printf(Locale.US, "  Best squad with a EUR %dm budget:    cost %s, model estimate %s%n",
                    MAX_BUDGET, m(totalCost(unlimited)), m(totalEst(unlimited)));

        risk(all, squad);
    }

    /** A budget level. The budget is the median "value of the club's 11 most valuable regulars"
     *  among the clubs in the group. It is a squad value, not a transfer budget. */
    record Tier(String key, String label, int budget, List<String> clubs) {}

    static Map<String, Tier> tiers(List<Player> all) {
        Map<String, List<Long>> byClub = new HashMap<>();
        for (Player p : all) byClub.computeIfAbsent(p.club(), k -> new ArrayList<>()).add(p.value());
        List<Map.Entry<String, Double>> xi = new ArrayList<>();
        for (Map.Entry<String, List<Long>> e : byClub.entrySet()) {
            if (e.getValue().size() < 11) continue;               // a club needs 11 regulars
            List<Long> values = new ArrayList<>(e.getValue());
            values.sort(Comparator.reverseOrder());
            double sum = 0;
            for (int i = 0; i < 11; i++) sum += values.get(i) / 1e6;
            xi.add(Map.entry(e.getKey(), sum));
        }
        Map<String, Tier> result = new LinkedHashMap<>();
        int n = xi.size();
        if (n < 6) return result;
        xi.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        int edge = (int) Math.round(n * 0.3);                     // 6 of 20 clubs at each end
        String[][] names = {{"rich", "Big budget"}, {"mid", "Middle budget"}, {"low", "Small budget"}};
        int[][] ranges = {{0, edge}, {edge, n - edge}, {n - edge, n}};
        for (int t = 0; t < 3; t++) {
            List<Map.Entry<String, Double>> group = xi.subList(ranges[t][0], ranges[t][1]);
            List<Double> values = group.stream().map(Map.Entry::getValue).sorted().toList();
            double median = values.size() % 2 == 1 ? values.get(values.size() / 2)
                    : (values.get(values.size() / 2 - 1) + values.get(values.size() / 2)) / 2;
            List<String> clubs = group.stream().map(Map.Entry::getKey).toList();
            result.put(names[t][0], new Tier(names[t][0],
                    names[t][1] + " (" + (t == 0 ? "top " + edge : t == 1 ? "middle " + (n - 2 * edge) : "bottom " + edge) + " clubs)",
                    (int) Math.max(1, Math.min(MAX_BUDGET, Math.round(median))), clubs));
        }
        return result;
    }

    static int[] parseFormation(String text) {
        String[] f = text.split("-");
        if (f.length != 3 && f.length != 4) return null;          // 4-3-3 or 4-2-3-1
        try {
            // with four numbers, the two middle lines are both midfielders (the data has one "MF" group)
            int d = Integer.parseInt(f[0]);
            int mid = f.length == 3 ? Integer.parseInt(f[1]) : Integer.parseInt(f[1]) + Integer.parseInt(f[2]);
            int fw = Integer.parseInt(f[f.length - 1]);
            if (d < 0 || mid < 0 || fw < 0 || d > 6 || mid > 6 || fw > 6 || d + mid + fw != 10) return null;
            return new int[]{1, d, mid, fw};
        } catch (NumberFormatException e) { return null; }
    }

    // ---------- data ----------

    /** Reads data/model_<SEASON>.csv, written by Model.java. */
    static List<Player> load() throws IOException {
        Path file = Path.of("data", "model_" + SEASON + ".csv");
        List<Player> players = new ArrayList<>();
        if (!Files.exists(file)) { System.out.println(file + " not found. Run: java Model.java"); return players; }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            String[] f = lines.get(i).split(",", -1);
            try {
                if (f.length < 9 || f[8].isBlank()) continue;
                long value = (long) Double.parseDouble(f[5].trim());
                double model = Double.parseDouble(f[8].trim());
                if (value <= 0 || model <= 0) continue;
                players.add(new Player(f[0], f[1], f[2], Integer.parseInt(f[3].trim()),
                        Integer.parseInt(f[4].trim()), value, model));
            } catch (RuntimeException e) { /* skip a bad row */ }
        }
        return players;
    }

    // ---------- the optimiser ----------

    /** Best choice of exactly k players from one position, for every budget c from 0 to B.
     *  best[c] = highest total estimate whose total cost is at most c (or -infinity). */
    static class Choice {
        final List<Player> items;
        final int k;
        final double[] best;
        final boolean[][][] take;     // take[item][j][c]: did this item improve f[j][c]?

        Choice(List<Player> items, int k, int budget) {
            this.items = items;
            this.k = k;
            double[][] f = new double[k + 1][budget + 1];
            for (int j = 1; j <= k; j++) Arrays.fill(f[j], Double.NEGATIVE_INFINITY);
            take = new boolean[items.size()][k + 1][budget + 1];
            for (int i = 0; i < items.size(); i++) {
                int cost = items.get(i).cost();
                double value = items.get(i).est();
                for (int j = k; j >= 1; j--) {            // downwards: each player is used at most once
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

        /** Walks back through the table to list the chosen players for a budget of c. */
        List<Player> pick(int c) {
            List<Player> chosen = new ArrayList<>();
            int j = k;
            for (int i = items.size() - 1; i >= 0 && j > 0; i--) {
                if (take[i][j][c]) {
                    chosen.add(items.get(i));
                    c -= items.get(i).cost();
                    j--;
                }
            }
            return chosen;
        }
    }

    /** Returns the best squad, or null if none fits. slots = {GK, DF, MF, FW}. */
    static List<Player> solve(List<Player> all, int[] slots, int budget) {
        Choice[] choice = new Choice[4];
        for (int p = 0; p < 4; p++) {
            final String pos = POSITIONS[p];
            choice[p] = new Choice(all.stream().filter(x -> x.position().equals(pos)).toList(), slots[p], budget);
        }
        // Combine the positions one after another: split the budget between "so far" and the next one.
        double[] so_far = choice[0].best;
        int[][] split = new int[4][];
        for (int p = 1; p < 4; p++) {
            double[] next = new double[budget + 1];
            split[p] = new int[budget + 1];
            for (int c = 0; c <= budget; c++) {
                double top = Double.NEGATIVE_INFINITY;
                for (int c1 = 0; c1 <= c; c1++) {
                    double a = so_far[c1], b = choice[p].best[c - c1];
                    if (a == Double.NEGATIVE_INFINITY || b == Double.NEGATIVE_INFINITY) continue;
                    if (a + b > top) { top = a + b; split[p][c] = c1; }
                }
                next[c] = top;
            }
            so_far = next;
        }
        if (so_far[budget] == Double.NEGATIVE_INFINITY) return null;

        List<Player> squad = new ArrayList<>();
        int c = budget;
        for (int p = 3; p >= 1; p--) {
            int c1 = split[p][c];
            squad.addAll(0, choice[p].pick(c - c1));
            c = c1;
        }
        squad.addAll(0, choice[0].pick(c));
        return squad;
    }

    /** The most expensive players in every slot, ignoring the budget (a naive comparison). */
    static List<Player> mostExpensive(List<Player> all, int[] slots) {
        List<Player> squad = new ArrayList<>();
        for (int p = 0; p < 4; p++) {
            final String pos = POSITIONS[p];
            List<Player> list = new ArrayList<>(all.stream().filter(x -> x.position().equals(pos)).toList());
            list.sort(Comparator.comparingLong(Player::value).reversed());
            if (list.size() < slots[p]) return null;
            squad.addAll(list.subList(0, slots[p]));
        }
        return squad;
    }

    // ---------- reporting ----------

    static int totalCost(List<Player> squad) { return squad.stream().mapToInt(Player::cost).sum(); }
    static double totalEst(List<Player> squad) { return squad.stream().mapToDouble(Player::est).sum(); }
    static String m(double millions) { return String.format(Locale.US, "EUR %.1fm", millions); }

    static String flags(Player p) {
        List<String> f = new ArrayList<>();
        if (p.minutes() < 1000) f.add("few minutes");
        if (p.age() >= 31) f.add("age 31+");
        if (p.age() <= 20) f.add("age 20 or less");
        return String.join(", ", f);
    }

    static String cut(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "."; }

    static void printSquad(String title, List<Player> squad, int budget) {
        System.out.println(title);
        System.out.printf(Locale.US, "  %-3s %-24s %-22s %3s %7s %9s %9s  %s%n",
                "Pos", "Player", "Club", "Age", "Minutes", "Value", "Model", "Flags");
        for (Player p : squad)
            System.out.printf(Locale.US, "  %-3s %-24s %-22s %3d %7d %8.1fm %8.1fm  %s%n",
                    p.position(), cut(p.name(), 24), cut(p.club(), 22), p.age(), p.minutes(),
                    p.value() / 1e6, p.est(), flags(p));
        System.out.printf(Locale.US, "  Total cost (rounded up to whole millions): %s of %s%n", m(totalCost(squad)), m(budget));
        System.out.printf(Locale.US, "  Total model estimate: %s%n", m(totalEst(squad)));
    }

    // ---------- risk ----------

    static void risk(List<Player> all, List<Player> squad) {
        // How wrong is the model for a typical player? Standard deviation of ln(value / model),
        // measured on players the model never saw (out-of-sample).
        double mean = 0;
        for (Player p : all) mean += Math.log(p.value() / p.model());
        mean /= all.size();
        double var = 0;
        for (Player p : all) var += Math.pow(Math.log(p.value() / p.model()) - mean, 2);
        double sigma = Math.sqrt(var / (all.size() - 1));

        // Monte Carlo: give every player a random error with the same spread, add up the squad.
        // The error is shifted by sigma^2/2 so that, on average, a player's simulated worth equals his estimate.
        Random random = new Random(SEED);
        double[] totals = new double[SIMULATIONS];
        int cost = totalCost(squad);
        for (int s = 0; s < SIMULATIONS; s++) {
            double sum = 0;
            for (Player p : squad) sum += p.est() * Math.exp(sigma * random.nextGaussian() - sigma * sigma / 2);
            totals[s] = sum;
        }
        Arrays.sort(totals);
        double biggest = squad.stream().mapToInt(Player::cost).max().orElse(0);
        long flagged = squad.stream().filter(p -> !flags(p).isEmpty()).count();

        System.out.println();
        System.out.println("Risk");
        System.out.printf(Locale.US, "  Model error for a typical player: sigma %.2f on the log scale (about +-%.0f%%)%n",
                sigma, 100 * (Math.exp(sigma) - 1));
        System.out.printf(Locale.US, "  Spread of the squad estimate if the model's errors are random (%,d runs): 5%% %s, 95%% %s%n",
                SIMULATIONS, m(totals[(int) (0.05 * SIMULATIONS)]), m(totals[(int) (0.95 * SIMULATIONS)]));
        double gap = totalEst(squad) - cost;
        System.out.printf(Locale.US, "  Gap between model estimate and cost: %s%n", m(gap));
        System.out.println("  How much of that gap is real? The squad was PICKED for its big gaps, so part of it is luck.");
        for (double share : new double[]{1.0, 0.5, 0.25})
            System.out.printf(Locale.US, "    If %3.0f%% of the gap is real: squad worth about %s (%s %s the cost)%n",
                    share * 100, m(cost + share * gap), m(share * gap), gap >= 0 ? "above" : "below");
        System.out.printf(Locale.US, "  Most expensive player is %.0f%% of the cost; %d of %d players have a flag%n",
                100 * biggest / cost, flagged, squad.size());
        System.out.println();
        System.out.println("Reading this honestly");
        System.out.println("  - The model estimate is not quality. It is what the numbers (age, goals, assists, minutes) would");
        System.out.println("    be worth. A squad picked for the biggest gap tends to pick players the market values LOW for a");
        System.out.println("    reason the model cannot see (club, injury, contract): the winner's curse.");
        System.out.println("  - The simulation gives every player the same independent error. Real errors are correlated and");
        System.out.println("    larger for stars, so the true uncertainty is bigger than shown.");
        System.out.println("  - The squad ignores chemistry, formation fit and whether the clubs would sell.");
    }
}
