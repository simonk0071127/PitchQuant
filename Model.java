import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.Period;
import java.util.*;

/** Estimates market values with linear regression and compares it with the baseline.
 *
 *   ln(value) = b0 + b1*(age-26) + b2*(age-26)^2 + b3*goals/90 + b4*assists/90
 *               + b5*minutes/1000 + (one 0/1 column for each position category except the reference)
 *
 *  Two versions are compared on exactly the same players:
 *    A = four position groups (GK = reference, then DF, MF, FW)
 *    B = detailed positions from the data (Centre-Back, Left Winger, ...), when the data has them
 *  The one with the better out-of-sample R-squared is written to data/model_<season>.csv.
 *
 *  Run with:  java Model.java */
public class Model {
    static final String SEASON = "2025-26";
    static final LocalDate AS_OF = LocalDate.of(2026, 6, 30);
    static final int MIN_MINUTES = 450;        // fewer minutes -> per-90 numbers are unreliable
    static final long MIN_VALUE = 5_000_000;   // only used for the "gap" lists at the end
    static final int FOLDS = 5;
    static final long SEED = 42;               // fixed seed -> same result every run
    static final int MIN_GROUP = 5;
    static final int MIN_CATEGORY = 10;        // a detailed position needs at least 10 players

    record Player(String name, String club, String position, String sub, int age, int minutes,
                  int goals, int assists, long value) {}

    static final Map<String, Integer> SUB_COUNTS = new HashMap<>();

    /** The detailed position, or "DF (other)" when that position has too few players. */
    static String detailedCategory(Player p) {
        boolean usable = !p.sub().isBlank() && SUB_COUNTS.getOrDefault(p.sub(), 0) >= MIN_CATEGORY;
        return usable ? p.sub() : p.position() + " (other)";
    }

    /** A model recipe: which position columns it uses. */
    record Spec(String label, boolean detailed, List<String> dummies) {
        String[] names() {
            List<String> names = new ArrayList<>(List.of("intercept", "age - 26", "(age - 26)^2", "goals per 90",
                    "assists per 90", "minutes (thousands)"));
            for (String d : dummies) names.add("position " + d);
            return names.toArray(new String[0]);
        }

        /** The numbers the model sees for one player (first one is always 1 = intercept). */
        double[] features(Player p) {
            double a = p.age() - 26;
            double[] x = new double[6 + dummies.size()];
            x[0] = 1;
            x[1] = a;
            x[2] = a * a;
            x[3] = p.goals() * 90.0 / p.minutes();
            x[4] = p.assists() * 90.0 / p.minutes();
            x[5] = p.minutes() / 1000.0;
            String category = detailed ? detailedCategory(p) : p.position();
            for (int i = 0; i < dummies.size(); i++) x[6 + i] = dummies.get(i).equals(category) ? 1 : 0;
            return x;
        }
    }

    public static void main(String[] args) throws IOException {
        List<Player> all = load();
        if (all.size() < 50) {
            System.out.println("Not enough players (" + all.size() + "). Run java BuildCsv.java first.");
            return;
        }
        try {
            run(all);
        } catch (IllegalStateException e) {
            System.out.println("Model could not be fitted: " + e.getMessage());
        }
    }

    static void run(List<Player> all) throws IOException {
        int n = all.size();
        for (Player p : all) if (!p.sub().isBlank()) SUB_COUNTS.merge(p.sub(), 1, Integer::sum);

        // ---- the recipes ----
        List<Spec> specs = new ArrayList<>();
        specs.add(new Spec("A: 4 groups", false, List.of("DF", "MF", "FW")));
        long withSub = all.stream().filter(p -> !p.sub().isBlank()).count();
        if (withSub >= n / 2) {
            TreeSet<String> categories = new TreeSet<>();
            for (Player p : all) categories.add(detailedCategory(p));
            String reference = categories.contains("Goalkeeper") ? "Goalkeeper" : categories.first();
            categories.remove(reference);
            specs.add(new Spec("B: detailed", true, new ArrayList<>(categories)));
        }

        // ---- 5-fold cross-validation: every player is predicted by a model that never saw him ----
        List<Player> shuffled = new ArrayList<>(all);
        Collections.shuffle(shuffled, new Random(SEED));
        double[] base = new double[n];
        for (int f = 0; f < FOLDS; f++) {
            List<Player> train = new ArrayList<>();
            for (int i = 0; i < n; i++) if (i % FOLDS != f) train.add(shuffled.get(i));
            for (int i = f; i < n; i += FOLDS) base[i] = baseline(train, shuffled.get(i));
        }
        List<double[]> predictions = new ArrayList<>();
        for (Spec spec : specs) predictions.add(crossValidate(shuffled, spec));

        double[] actual = new double[n];
        for (int i = 0; i < n; i++) actual[i] = shuffled.get(i).value();
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < n; i++) if (!Double.isNaN(base[i])) idx.add(i);

        // ---- compare ----
        System.out.println("PitchQuant valuation model, Premier League " + SEASON.replace('-', '/'));
        System.out.println("Players used: " + n + " (market value known, at least " + MIN_MINUTES + " minutes)");
        System.out.println();
        System.out.println("Out-of-sample accuracy on " + idx.size() + " players (each predicted without being in the training data)");
        StringBuilder head = new StringBuilder(String.format(Locale.US, "  %-26s %10s", "", "Baseline"));
        for (Spec s : specs) head.append(String.format(Locale.US, " %13s", s.label().substring(0, 1) + ": " + (s.detailed() ? "detailed" : "4 groups")));
        System.out.println(head);
        for (int kind = 0; kind < 4; kind++) {
            String label = new String[]{"Average error (EUR m)", "Median error (EUR m)", "Typical error RMSE (EUR m)", "R-squared (log scale)"}[kind];
            StringBuilder row = new StringBuilder(String.format(Locale.US, "  %-26s %10s", label, metric(base, actual, idx, kind)));
            for (double[] p : predictions) row.append(String.format(Locale.US, " %13s", metric(p, actual, idx, kind)));
            System.out.println(row);
        }

        // winner = best R-squared; a tie goes to the simpler model A
        int winner = 0;
        double best = r2(predictions.get(0), actual, idx);
        for (int s = 1; s < specs.size(); s++) {
            double r = r2(predictions.get(s), actual, idx);
            if (r > best + 1e-9) { best = r; winner = s; }
        }
        double[] model = predictions.get(winner);
        int better = 0;
        for (int i : idx) if (Math.abs(model[i] - actual[i]) < Math.abs(base[i] - actual[i])) better++;
        System.out.printf(Locale.US, "  The winner is model %s. It is closer than the baseline for %d of %d players (%.0f%%).%n",
                specs.get(winner).label().charAt(0), better, idx.size(), 100.0 * better / idx.size());
        if (specs.size() > 1) {
            int moreAccurate = 0;
            double[] a = predictions.get(0), b = predictions.get(1);
            for (int i : idx) if (Math.abs(b[i] - actual[i]) < Math.abs(a[i] - actual[i])) moreAccurate++;
            System.out.printf(Locale.US, "  Detailed (B) is closer than 4 groups (A) for %d of %d players (%.0f%%). Near 50%% means no real difference.%n",
                    moreAccurate, idx.size(), 100.0 * moreAccurate / idx.size());
            System.out.println("  (Choosing the winner on the same cross-validation makes its numbers a little optimistic.)");
        } else {
            System.out.println("  The data has no detailed positions, so only model A was fitted. Run java BuildCsv.java again.");
        }
        System.out.println();

        // ---- full model, only to show the coefficients ----
        Spec chosen = specs.get(winner);
        double[] beta = fit(all, chosen);
        String[] names = chosen.names();
        System.out.println("Coefficients of model " + chosen.label().charAt(0) + " (fitted on all " + n + " players)");
        for (int i = 0; i < beta.length; i++)
            System.out.printf(Locale.US, "  %-28s %9.4f   x%.2f per +1%n", names[i], beta[i], Math.exp(beta[i]));
        System.out.println("  (x1.10 means: +1 of this number raises the value by about 10%)");
        System.out.println("  Position columns are compared with the reference (goalkeepers).");
        System.out.println();

        // ---- gaps ----
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < n; i++) if (actual[i] >= MIN_VALUE) candidates.add(i);
        candidates.sort(Comparator.comparingDouble((Integer i) -> (model[i] - actual[i]) / actual[i]).reversed());
        System.out.println("Model value ABOVE reported value (value >= EUR " + MIN_VALUE / 1_000_000 + "m). Candidates, not verdicts.");
        printGaps(candidates, shuffled, model, actual, 10);
        Collections.reverse(candidates);
        System.out.println("Model value BELOW reported value");
        printGaps(candidates, shuffled, model, actual, 10);
        System.out.println();
        System.out.println("Reading this honestly: the model only knows age, position, goals, assists and");
        System.out.println("minutes. It does not know the club, fame or contract. A gap is a question to");
        System.out.println("investigate, not proof that a player is mispriced.");

        // ---- save out-of-sample estimates for the website ----
        List<String> out = new ArrayList<>();
        out.add("name,club,position,age,minutes,value_eur,fold,baseline_eur,model_eur,sub_position");
        for (int i = 0; i < n; i++) {
            Player p = shuffled.get(i);
            out.add(String.join(",", p.name(), p.club(), p.position(), "" + p.age(), "" + p.minutes(),
                    "" + p.value(), "" + (i % FOLDS),
                    Double.isNaN(base[i]) ? "" : String.format(Locale.US, "%.0f", base[i]),
                    String.format(Locale.US, "%.0f", model[i]), p.sub()));
        }
        Path target = Path.of("data", "model_" + SEASON + ".csv");
        Files.write(target, out);
        System.out.println("Saved " + n + " estimates (model " + chosen.label().charAt(0) + ") to " + target);
    }

    // ---------- data ----------

    static List<Player> load() throws IOException {
        Path file = Path.of("data", "players_" + SEASON + ".csv");
        List<Player> players = new ArrayList<>();
        if (!Files.exists(file)) { System.out.println(file + " not found. Run java BuildCsv.java"); return players; }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            String[] f = lines.get(i).split(",", -1);
            try {
                // 11 columns (old file) or 12 columns (with sub_position at the end)
                if (f.length < 11 || f[3].isBlank() || f[4].isBlank() || f[8].isBlank()) continue;
                int minutes = Integer.parseInt(f[5].trim());
                long value = (long) Double.parseDouble(f[8].trim());
                if (minutes < MIN_MINUTES || value <= 0) continue;   // log needs a positive value
                int age = Period.between(LocalDate.parse(f[4].trim()), AS_OF).getYears();
                String sub = f.length > 11 ? f[11].trim() : "";
                players.add(new Player(f[0], f[1], f[3], sub, age, minutes, Integer.parseInt(f[6].trim()),
                        Integer.parseInt(f[7].trim()), value));
            } catch (RuntimeException e) { /* skip unreadable rows */ }
        }
        return players;
    }

    // ---------- the baseline (same idea as the website) ----------

    static String ageGroup(int age) {
        return age <= 20 ? "a" : age <= 23 ? "b" : age <= 26 ? "c" : age <= 29 ? "d" : "e";
    }

    /** Median value of TRAINING players with the same position and age group; NaN if too few. */
    static double baseline(List<Player> train, Player p) {
        List<Double> group = new ArrayList<>(), position = new ArrayList<>();
        for (Player t : train) {
            if (!t.position().equals(p.position())) continue;
            position.add((double) t.value());
            if (ageGroup(t.age()).equals(ageGroup(p.age()))) group.add((double) t.value());
        }
        if (group.size() >= MIN_GROUP) return median(group);
        if (position.size() >= MIN_GROUP) return median(position);
        return Double.NaN;
    }

    static double median(List<Double> values) {
        List<Double> s = new ArrayList<>(values);
        Collections.sort(s);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
    }

    // ---------- regression ----------

    static double dot(double[] a, double[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) sum += a[i] * b[i];
        return sum;
    }

    /** Every player predicted by a model fitted on the other four folds. */
    static double[] crossValidate(List<Player> shuffled, Spec spec) {
        int n = shuffled.size();
        double[] out = new double[n];
        for (int f = 0; f < FOLDS; f++) {
            List<Player> train = new ArrayList<>();
            for (int i = 0; i < n; i++) if (i % FOLDS != f) train.add(shuffled.get(i));
            double[] beta = fit(train, spec);
            for (int i = f; i < n; i += FOLDS) out[i] = Math.exp(dot(beta, spec.features(shuffled.get(i))));
        }
        return out;
    }

    /** Least squares: find b that minimizes the sum of (ln(value) - x.b)^2.
     *  The "normal equations" (X'X) b = X'y give the answer. */
    static double[] fit(List<Player> train, Spec spec) {
        int k = spec.names().length;
        double[][] a = new double[k][k + 1];            // X'X with X'y as the last column
        for (Player p : train) {
            double[] x = spec.features(p);
            double y = Math.log(p.value());
            for (int i = 0; i < k; i++) {
                for (int j = 0; j < k; j++) a[i][j] += x[i] * x[j];
                a[i][k] += x[i] * y;
            }
        }
        return solve(a);
    }

    /** Solves a system of equations by Gauss-Jordan elimination with row swapping. */
    static double[] solve(double[][] a) {
        int n = a.length;
        for (int c = 0; c < n; c++) {
            int pivot = c;
            for (int r = c + 1; r < n; r++) if (Math.abs(a[r][c]) > Math.abs(a[pivot][c])) pivot = r;
            if (Math.abs(a[pivot][c]) < 1e-9)
                throw new IllegalStateException("some features are redundant (collinear), so there is no unique answer.");
            double[] swap = a[c]; a[c] = a[pivot]; a[pivot] = swap;
            for (int r = 0; r < n; r++) {
                if (r == c) continue;
                double factor = a[r][c] / a[c][c];
                for (int k = c; k <= n; k++) a[r][k] -= factor * a[c][k];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = a[i][n] / a[i][i];
        return x;
    }

    // ---------- reporting ----------

    static double r2(double[] pred, double[] actual, List<Integer> idx) {
        double mean = 0;
        for (int i : idx) mean += Math.log(actual[i]);
        mean /= idx.size();
        double sse = 0, sst = 0;
        for (int i : idx) {
            sse += Math.pow(Math.log(actual[i]) - Math.log(pred[i]), 2);
            sst += Math.pow(Math.log(actual[i]) - mean, 2);
        }
        return 1 - sse / sst;
    }

    static String metric(double[] pred, double[] actual, List<Integer> idx, int kind) {
        if (kind == 3) return String.format(Locale.US, "%.3f", r2(pred, actual, idx));
        List<Double> errors = new ArrayList<>();
        for (int i : idx) errors.add(Math.abs(pred[i] - actual[i]) / 1e6);
        double value;
        if (kind == 0) value = errors.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        else if (kind == 1) value = median(errors);
        else value = Math.sqrt(errors.stream().mapToDouble(e -> e * e).average().orElse(0));
        return String.format(Locale.US, "%.2f", value);
    }

    static void printGaps(List<Integer> order, List<Player> players, double[] model, double[] actual, int count) {
        System.out.printf(Locale.US, "  %-24s %-22s %9s %9s %8s%n", "Player", "Club", "Reported", "Model", "Gap");
        for (int r = 0; r < Math.min(count, order.size()); r++) {
            int i = order.get(r);
            System.out.printf(Locale.US, "  %-24s %-22s %8.1fm %8.1fm %+7.0f%%%n",
                    cut(players.get(i).name(), 24), cut(players.get(i).club(), 22),
                    actual[i] / 1e6, model[i] / 1e6, (model[i] - actual[i]) * 100 / actual[i]);
        }
    }

    static String cut(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "."; }
}
