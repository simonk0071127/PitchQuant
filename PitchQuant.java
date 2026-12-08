import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Scanner;

/** Reads the hand-typed EPL players and searches them by name. */
public class PitchQuant {
    public static void main(String[] args) throws IOException {
        List<String> lines = Files.readAllLines(Path.of("data", "manual_players.csv"));
        if (lines.size() < 2) {
            System.out.println("No players yet. Add rows to data/manual_players.csv");
            return;
        }

        Scanner input = new Scanner(System.in);
        System.out.print("Player name (Enter = all): ");
        String query = input.nextLine().trim().toLowerCase();

        // Start at 1 to skip the header line.
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            // -1 keeps empty cells at the end of a line.
            String[] f = lines.get(i).split(",", -1);
            if (f.length != 11) {
                System.out.println("Line " + (i + 1) + ": expected 11 columns, found " + f.length);
                continue;
            }
            if (!f[0].toLowerCase().contains(query)) continue;

            System.out.println(f[0] + " | " + f[1] + " | " + f[3]
                    + " | min " + show(f[5]) + " | G " + show(f[6])
                    + " | A " + show(f[7]) + " | EUR " + show(f[8])
                    + " | goals/90 " + per90(f[6], f[5]));
        }
    }

    static String show(String value) {
        return value.isBlank() ? "N/A" : value.trim();
    }

    /** Goals / minutes * 90. Missing data or 0 minutes gives N/A. */
    static String per90(String goals, String minutes) {
        if (goals.isBlank() || minutes.isBlank()) return "N/A";
        int m = Integer.parseInt(minutes.trim());
        if (m == 0) return "N/A";
        return String.format("%.2f", Integer.parseInt(goals.trim()) * 90.0 / m);
    }
}
