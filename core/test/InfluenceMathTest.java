import java.util.List;
import java.util.Map;
import java.util.Set;
import phonon.nodes.influence.InfluenceMath;
import phonon.nodes.influence.InfluenceMath.NationData;
import phonon.nodes.influence.InfluenceMath.TownData;
import phonon.nodes.influence.InfluenceSettings;

/** Checks the ported influence rules against the worked example in the Spheres Of Influence README. */
public final class InfluenceMathTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static int influence(InfluenceMath.Result r, String town, String nation) {
        return r.influences().getOrDefault(town, Map.of()).getOrDefault(nation, 0);
    }

    public static void main(String[] args) {
        InfluenceSettings s = InfluenceSettings.defaults();

        // README example: capital A of nation X, 20 residents and 100 chunks; X has 50 residents and 300 chunks.
        // Base 25.65, capital x1.4 = 35.91. Self x2 = 72.
        var a = new TownData("A", "X", "world", 0, 0, 20, 100, true);
        var x = new NationData("X", 50, 300, Set.of(), Set.of());
        var r = InfluenceMath.calculate(List.of(a), Map.of("X", x), s);
        check(influence(r, "A", "X") == 72, "self influence should be 72, got " + influence(r, "A", "X"));

        // Same targets as the README table, each measured with A as the only source.
        var nationless = new TownData("Free", null, "world", 650, 0, 0, 0, false);
        r = InfluenceMath.calculate(List.of(a, nationless), Map.of("X", x), s);
        check(influence(r, "Free", "X") == 9, "nationless town at 650 should get 9");

        var enemyNation = new NationData("Y", 0, 0, Set.of(), Set.of("X"));
        var enemyTown = new TownData("Hostile", "Y", "world", 900, 0, 0, 0, false);
        r = InfluenceMath.calculate(List.of(a, enemyTown), Map.of("X", x, "Y", enemyNation), s);
        check(influence(r, "Hostile", "X") == 3, "enemy town at 900 should get 3");

        // Other worlds and anything past max range get nothing.
        var nether = new TownData("Far", null, "nether", 0, 0, 0, 0, false);
        var tooFar = new TownData("Edge", null, "world", 3001, 0, 0, 0, false);
        r = InfluenceMath.calculate(List.of(a, nether, tooFar), Map.of("X", x), s);
        check(!r.influences().containsKey("Far") && !r.influences().containsKey("Edge"), "range and world limits");

        // A one-resident town of nation Z planted next to X's capital falls into X's sphere.
        var z = new NationData("Z", 1, 4, Set.of(), Set.of());
        var tiny = new TownData("Tiny", "Z", "world", 100, 0, 1, 4, true);
        r = InfluenceMath.calculate(List.of(a, tiny), Map.of("X", x, "Z", z), s);
        check("X".equals(r.sphere().get("Tiny")), "tiny town should be in X's sphere");
        check(r.foreignTowns().get("X").contains("Tiny"), "X should list Tiny as a foreign town");
        check("X".equals(r.sphere().get("A")) && !r.isForeign("A", "X"), "A stays in its own sphere");
        var order = List.copyOf(r.influences().get("Tiny").keySet());
        check(order.equals(List.of("X", "Z")), "influences are strongest first: " + order);

        // Marking X as an enemy cuts its pull: the same tiny town now keeps its own nation on top
        // only if X's reduced influence falls below its own. Check the multiplier is applied.
        var zEnemy = new NationData("Z", 1, 4, Set.of(), Set.of("X"));
        r = InfluenceMath.calculate(List.of(a, tiny), Map.of("X", x, "Z", zEnemy), s);
        check(influence(r, "Tiny", "X") == (int) Math.round(35.91 * 0.4), "enemy multiplier applied");

        // Ties go to the town's own nation.
        var tie = InfluenceMath.calculate(List.of(
                new TownData("P", "N1", "world", 0, 0, 5, 0, false),
                new TownData("Q", "N2", "world", 0, 0, 5, 0, false)),
                Map.of("N1", new NationData("N1", 0, 0, Set.of(), Set.of()),
                       "N2", new NationData("N2", 0, 0, Set.of(), Set.of())),
                new InfluenceSettings(true, 7, 3000, 200, 1, 1, 0, 0, 0, 1, 1, 1, 1, 1, true));
        check("N1".equals(tie.sphere().get("P")) && "N2".equals(tie.sphere().get("Q")), "ties keep own nation");

        // Settings read from config fall back to defaults for missing or bad values.
        var custom = InfluenceSettings.from(Map.of("maxRange", 500, "multipliers.allied", 2.5, "intervalMinutes", "oops"));
        check(custom.maxRange() == 500 && custom.alliedMultiplier() == 2.5 && custom.intervalMinutes() == 7, "settings parsing");

        System.out.println("PASS: influence maths matches the Spheres Of Influence worked example, ranges, spheres, ties, settings");
    }
}
