package phonon.nodes.influence;

import java.util.Map;

/**
 * Settings for nation spheres of influence.
 *
 * Plain values only, so the maths can be tested without a server.
 * Defaults match Spheres Of Influence For Towny (GooseWareMC, GPL-3.0),
 * whose influence rules this system ports to Nodes.
 */
public record InfluenceSettings(
        boolean enabled,
        int intervalMinutes,
        double maxRange,
        double dropOffIncrementRange,
        double dropOffExponent,
        double perTownResident,
        double perTownChunk,
        double perNationResident,
        double perNationChunk,
        double capitalMultiplier,
        double selfMultiplier,
        double sameNationMultiplier,
        double alliedMultiplier,
        double enemyMultiplier,
        boolean announceChanges) {

    public static InfluenceSettings defaults() {
        return new InfluenceSettings(true, 7, 3000, 200, 1,
                1, 0.05, 0.01, 0.0005,
                1.4, 2, 1.5, 1.2, 0.4, true);
    }

    /** Read from a flat map of the {@code influence:} config section (missing keys keep defaults). */
    public static InfluenceSettings from(Map<String, Object> values) {
        InfluenceSettings d = defaults();
        return new InfluenceSettings(
                bool(values, "enabled", d.enabled),
                (int) Math.max(1, num(values, "intervalMinutes", d.intervalMinutes)),
                Math.max(1, num(values, "maxRange", d.maxRange)),
                Math.max(0, num(values, "dropOff.incrementRange", d.dropOffIncrementRange)),
                Math.max(0, num(values, "dropOff.exponent", d.dropOffExponent)),
                num(values, "power.perTownResident", d.perTownResident),
                num(values, "power.perTownChunk", d.perTownChunk),
                num(values, "power.perNationResident", d.perNationResident),
                num(values, "power.perNationChunk", d.perNationChunk),
                num(values, "multipliers.capital", d.capitalMultiplier),
                num(values, "multipliers.selfInfluence", d.selfMultiplier),
                num(values, "multipliers.sameNation", d.sameNationMultiplier),
                num(values, "multipliers.allied", d.alliedMultiplier),
                num(values, "multipliers.enemy", d.enemyMultiplier),
                bool(values, "announceChanges", d.announceChanges));
    }

    private static double num(Map<String, Object> values, String key, double fallback) {
        return values.get(key) instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : fallback;
    }

    private static boolean bool(Map<String, Object> values, String key, boolean fallback) {
        return values.get(key) instanceof Boolean b ? b : fallback;
    }
}
