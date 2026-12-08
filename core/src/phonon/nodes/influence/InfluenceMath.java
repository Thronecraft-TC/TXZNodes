package phonon.nodes.influence;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure influence calculation for Nodes towns and nations.
 *
 * Every town in a nation is a source of influence for that nation. Every town is a target
 * that soaks up influence from nearby sources (including itself). A town belongs to the
 * sphere of whichever nation influences it most. Ported from Spheres Of Influence For Towny
 * by Goosius (GooseWareMC, GPL-3.0), adapted to Nodes territories and chunks.
 */
public final class InfluenceMath {
    private InfluenceMath() {}

    /** A town as seen by the calculation. {@code nation} is null for a nationless town. */
    public record TownData(String name, String nation, String world, double x, double z,
                           int residents, int chunks, boolean capital) {
        public TownData {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(world, "world");
        }
    }

    /** A nation as seen by the calculation. Allies and enemies are nation names. */
    public record NationData(String name, int residents, int chunks, Set<String> allies, Set<String> enemies) {
        public NationData {
            Objects.requireNonNull(name, "name");
            allies = allies == null ? Set.of() : Set.copyOf(allies);
            enemies = enemies == null ? Set.of() : Set.copyOf(enemies);
        }
    }

    /**
     * @param influences   town -> (nation -> whole-number influence), strongest first.
     * @param sphere       town -> nation whose sphere it is in (its strongest influence).
     * @param foreignTowns nation -> towns outside that nation which are in its sphere.
     */
    public record Result(Map<String, Map<String, Integer>> influences,
                         Map<String, String> sphere,
                         Map<String, Set<String>> foreignTowns) {
        public boolean isForeign(String town, String ownNation) {
            String top = sphere.get(town);
            return top != null && !top.equals(ownNation);
        }
    }

    public static Result calculate(Collection<TownData> towns, Map<String, NationData> nations, InfluenceSettings s) {
        Map<String, Double> nationPower = new HashMap<>();
        Map<String, Double> basePower = new HashMap<>();
        Grid sources = new Grid(Math.max(1, s.maxRange()));

        for (TownData town : towns) {
            if (town.nation() == null) continue;
            NationData nation = nations.get(town.nation());
            if (nation == null) continue;
            double fromNation = nationPower.computeIfAbsent(nation.name(),
                    n -> nation.residents() * s.perNationResident() + nation.chunks() * s.perNationChunk());
            double power = town.residents() * s.perTownResident() + town.chunks() * s.perTownChunk() + fromNation;
            if (town.capital()) power *= s.capitalMultiplier();
            basePower.put(town.name(), power);
            sources.add(town);
        }

        Map<String, Map<String, Integer>> influences = new LinkedHashMap<>();
        Map<String, String> sphere = new LinkedHashMap<>();
        Map<String, Set<String>> foreign = new LinkedHashMap<>();

        for (TownData target : towns) {
            Map<String, Double> byNation = new HashMap<>();
            for (TownData source : sources.near(target)) {
                double power = power(source, basePower.get(source.name()), target, nations, s);
                if (power > 0) byNation.merge(source.nation(), power, Double::sum);
            }
            // Whole numbers only; anything rounding to zero is dropped and never shown or used.
            List<Map.Entry<String, Integer>> list = new ArrayList<>();
            byNation.forEach((nation, amount) -> {
                int rounded = (int) Math.round(amount);
                if (rounded > 0) list.add(Map.entry(nation, rounded));
            });
            if (list.isEmpty()) continue;
            list.sort(order(target.nation()));
            Map<String, Integer> sorted = new LinkedHashMap<>();
            for (var e : list) sorted.put(e.getKey(), e.getValue());
            influences.put(target.name(), sorted);

            String top = list.get(0).getKey();
            sphere.put(target.name(), top);
            if (!top.equals(target.nation())) foreign.computeIfAbsent(top, k -> new TreeSet<>()).add(target.name());
        }
        return new Result(influences, sphere, foreign);
    }

    /** Strongest first. On a tie the target's own nation wins; other ties break by name for stable results. */
    static Comparator<Map.Entry<String, Integer>> order(String ownNation) {
        return Comparator.comparingInt((Map.Entry<String, Integer> e) -> e.getValue()).reversed()
                .thenComparing(e -> !e.getKey().equals(ownNation))
                .thenComparing(Map.Entry::getKey);
    }

    static double power(TownData source, double base, TownData target, Map<String, NationData> nations, InfluenceSettings s) {
        if (!source.world().equals(target.world())) return 0;
        double distance = Math.hypot(source.x() - target.x(), source.z() - target.z());
        if (distance > s.maxRange()) return 0;
        return base * dynamicMultiplier(source, target, nations, s) * distanceMultiplier(distance, s);
    }

    /** Only the first multiplier that applies is used. */
    static double dynamicMultiplier(TownData source, TownData target, Map<String, NationData> nations, InfluenceSettings s) {
        if (source.name().equals(target.name())) return s.selfMultiplier();
        if (target.nation() == null) return 1;
        if (target.nation().equals(source.nation())) return s.sameNationMultiplier();
        NationData targetNation = nations.get(target.nation());
        if (targetNation == null) return 1;
        if (targetNation.allies().contains(source.nation())) return s.alliedMultiplier();
        if (targetNation.enemies().contains(source.nation())) return s.enemyMultiplier();
        return 1;
    }

    /** 1 / (1 + floor(distance / step)) ^ exponent. A step of 0 turns drop-off off. */
    static double distanceMultiplier(double distance, InfluenceSettings s) {
        if (s.dropOffIncrementRange() <= 0) return 1;
        int steps = (int) Math.floor(distance / s.dropOffIncrementRange());
        return 1.0 / Math.pow(1 + steps, s.dropOffExponent());
    }

    /** Buckets sources into cells the size of the max range, so each target checks only 9 cells. */
    private static final class Grid {
        private final double cell;
        private final Map<String, Map<Long, List<TownData>>> worlds = new HashMap<>();

        Grid(double cell) { this.cell = cell; }

        void add(TownData town) {
            worlds.computeIfAbsent(town.world(), k -> new HashMap<>())
                    .computeIfAbsent(key(cell(town.x()), cell(town.z())), k -> new ArrayList<>()).add(town);
        }

        List<TownData> near(TownData target) {
            var cells = worlds.get(target.world());
            if (cells == null) return List.of();
            List<TownData> out = new ArrayList<>();
            int cx = cell(target.x()), cz = cell(target.z());
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++) {
                    var list = cells.get(key(cx + dx, cz + dz));
                    if (list != null) out.addAll(list);
                }
            return out;
        }

        private int cell(double coord) { return (int) Math.floor(coord / cell); }

        private static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }
    }
}
