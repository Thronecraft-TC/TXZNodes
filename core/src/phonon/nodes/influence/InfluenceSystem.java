package phonon.nodes.influence;

import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import phonon.nodes.Message;
import phonon.nodes.Nodes;
import phonon.nodes.objects.Nation;
import phonon.nodes.objects.Resident;
import phonon.nodes.objects.Territory;
import phonon.nodes.objects.TerritoryId;
import phonon.nodes.objects.Town;

/**
 * Nation spheres of influence for Nodes.
 *
 * Runs the {@link InfluenceMath} calculation on a timer, keeps the latest result in memory,
 * writes it to {@code influence.json} for NodesMap, and serves {@code /influence} and
 * {@code /nodes influence}. It never changes towns, nations or claims.
 */
public final class InfluenceSystem implements CommandExecutor, TabCompleter {
    private static final String OK = "§6[Influence] §f";
    private static InfluenceSystem instance;

    private final JavaPlugin plugin;
    private final Path exportFile;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private InfluenceSettings settings;
    private BukkitTask task;
    private volatile InfluenceMath.Result result;
    private volatile long calculatedAt;
    private NodesBridge bridge;

    private InfluenceSystem(JavaPlugin plugin) {
        this.plugin = plugin;
        this.exportFile = plugin.getDataFolder().toPath().resolve("influence.json");
    }

    // ---------------------------------------------------------------- lifecycle

    public static void start(JavaPlugin owner) {
        if (instance != null) return;
        try {
            if (addMissingConfig(owner)) {
                owner.reloadConfig();
                owner.getLogger().info("Added influence settings to config.yml; previous file kept as config.yml.before-influence");
            }
        } catch (IOException | RuntimeException e) {
            owner.getLogger().log(Level.SEVERE, "Could not add influence settings to config.yml; using defaults", e);
        }
        InfluenceSystem system = new InfluenceSystem(owner);
        system.settings = readSettings(owner);
        PluginCommand command = owner.getCommand("influence");
        if (command != null) {
            command.setExecutor(system);
            command.setTabCompleter(system);
        } else {
            owner.getLogger().warning("Missing influence entry in plugin.yml; only /nodes influence will work");
        }
        system.bridge = NodesBridge.install(owner, system);
        instance = system;
        system.schedule(20L * 30); // let the world and other plugins finish loading first
        owner.getLogger().info(system.settings.enabled()
                ? "Spheres of influence enabled (every " + system.settings.intervalMinutes() + " min, range " + (int) system.settings.maxRange() + " blocks)."
                : "Spheres of influence disabled (influence.enabled=false).");
    }

    public static void stop() {
        if (instance == null) return;
        if (instance.task != null) instance.task.cancel();
        if (instance.bridge != null) instance.bridge.uninstall();
        instance = null;
    }

    private void schedule(long delayTicks) {
        if (task != null) task.cancel();
        task = null;
        if (!settings.enabled()) return;
        long period = settings.intervalMinutes() * 60L * 20L;
        task = Bukkit.getScheduler().runTaskTimer(plugin, () -> recalculate(null), delayTicks, period);
    }

    private static InfluenceSettings readSettings(JavaPlugin owner) {
        ConfigurationSection section = owner.getConfig().getConfigurationSection("influence");
        return section == null ? InfluenceSettings.defaults() : InfluenceSettings.from(section.getValues(true));
    }

    /** Append the default influence block to an existing config.yml, keeping its comments. */
    private static boolean addMissingConfig(JavaPlugin owner) throws IOException {
        Path config = owner.getDataFolder().toPath().resolve("config.yml");
        if (Files.notExists(config)) owner.saveDefaultConfig();
        String text = Files.readString(config, StandardCharsets.UTF_8);
        if (text.matches("(?s)(.*\\n)?influence:\\s*(\\n.*)?")) return false;
        String block;
        try (InputStream in = owner.getResource("influence-defaults.yml")) {
            if (in == null) throw new IllegalStateException("influence-defaults.yml missing from the plugin jar");
            block = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Files.copy(config, config.resolveSibling("config.yml.before-influence"), StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(config, (text.endsWith("\n") ? text : text + "\n") + block, StandardCharsets.UTF_8);
        return true;
    }

    // ---------------------------------------------------------------- calculation

    /** Recalculate on the main thread. Returns false if a run is already in progress. */
    private boolean recalculate(CommandSender requester) {
        if (!running.compareAndSet(false, true)) return false;
        try {
            Snapshot snap = Snapshot.take();
            InfluenceMath.Result previous = result;
            InfluenceMath.Result next = InfluenceMath.calculate(snap.towns.values(), snap.nations, settings);
            result = next;
            calculatedAt = System.currentTimeMillis();
            if (previous != null && settings.announceChanges()) announce(previous, next, snap);
            String json = exportJson(next, snap, calculatedAt);
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> writeExport(json));
            if (requester != null) Message.INSTANCE.print(requester, OK + "Recalculated influence for " + snap.towns.size() + " towns.");
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.SEVERE, "Problem calculating nation influence", e);
            if (requester != null) Message.INSTANCE.error(requester, "Influence recalculation failed; see the console.");
        } finally {
            running.set(false);
        }
        return true;
    }

    private void announce(InfluenceMath.Result before, InfluenceMath.Result after, Snapshot snap) {
        for (InfluenceMath.TownData town : snap.towns.values()) {
            String was = before.sphere().get(town.name());
            String now = after.sphere().get(town.name());
            if (was == null || now == null || was.equals(now)) continue;
            String text = now.equals(town.nation())
                    ? OK + "§e" + town.name() + "§f is back in " + now + "'s sphere of influence."
                    : OK + "§e" + town.name() + "§f has fallen into §e" + now + "§f's sphere of influence.";
            Town live = snap.liveTowns.get(town.name());
            Set<Player> audience = new HashSet<>();
            if (live != null) for (Resident r : live.getResidents()) addOnline(audience, r);
            Nation gainer = snap.liveNations.get(now);
            if (gainer != null) for (Resident r : gainer.getResidents()) addOnline(audience, r);
            for (Player p : audience) p.sendMessage(text);
        }
    }

    private static void addOnline(Set<Player> audience, Resident resident) {
        Player p = Bukkit.getPlayer(resident.getUuid());
        if (p != null) audience.add(p);
    }

    /** What the calculation reads from Nodes. Taken on the main thread. */
    private static final class Snapshot {
        final Map<String, InfluenceMath.TownData> towns = new LinkedHashMap<>();
        final Map<String, InfluenceMath.NationData> nations = new HashMap<>();
        final Map<String, Town> liveTowns = new HashMap<>();
        final Map<String, Nation> liveNations = new HashMap<>();

        static Snapshot take() {
            Snapshot s = new Snapshot();
            Map<TerritoryId, Territory> territories = Nodes.INSTANCE.getTerritories$nodes();
            Map<Town, Integer> chunks = new HashMap<>();
            for (Town town : new ArrayList<>(Nodes.INSTANCE.getTowns$nodes().values())) {
                int count = 0;
                for (TerritoryId id : town.getTerritories()) {
                    Territory t = territories.get(id);
                    if (t != null) count += t.getChunks().size();
                }
                chunks.put(town, count);
            }
            for (Nation nation : new ArrayList<>(Nodes.INSTANCE.getNations$nodes().values())) {
                int nationChunks = 0;
                for (Town t : nation.getTowns()) nationChunks += chunks.getOrDefault(t, 0);
                s.nations.put(nation.getName(), new InfluenceMath.NationData(nation.getName(), nation.getResidents().size(),
                        nationChunks, names(nation.getAllies()), names(nation.getEnemies())));
                s.liveNations.put(nation.getName(), nation);
            }
            for (var entry : chunks.entrySet()) {
                Town town = entry.getKey();
                double[] home = home(town, territories);
                if (home == null) continue;
                Nation nation = town.getNation();
                String world = town.getSpawnpoint() != null && town.getSpawnpoint().getWorld() != null
                        ? town.getSpawnpoint().getWorld().getName() : "nodes";
                s.towns.put(town.getName(), new InfluenceMath.TownData(town.getName(), nation == null ? null : nation.getName(),
                        world, home[0], home[1], town.getResidents().size(), entry.getValue(),
                        nation != null && nation.getCapital() == town));
                s.liveTowns.put(town.getName(), town);
            }
            return s;
        }

        private static Set<String> names(Set<Nation> nations) {
            Set<String> out = new HashSet<>();
            for (Nation n : nations) out.add(n.getName());
            return out;
        }

        /** Block X/Z of the centre of the town's home territory core chunk, or its spawn if that is unknown. */
        private static double[] home(Town town, Map<TerritoryId, Territory> territories) {
            Territory homeTerritory = homeTerritory(town, territories);
            if (homeTerritory != null && homeTerritory.getCore() != null)
                return new double[] {homeTerritory.getCore().getX() * 16 + 8, homeTerritory.getCore().getZ() * 16 + 8};
            Location spawn = town.getSpawnpoint();
            return spawn == null ? null : new double[] {spawn.getX(), spawn.getZ()};
        }

        private static Method homeGetter;
        private static Method boxId;

        /** Town.home is a Kotlin inline class, so Java reaches it through its compiled method names. */
        private static Territory homeTerritory(Town town, Map<TerritoryId, Territory> territories) {
            try {
                if (homeGetter == null) {
                    homeGetter = Town.class.getMethod("getHome-L9_GXOM");
                    boxId = TerritoryId.class.getMethod("box-impl", int.class);
                }
                Object id = boxId.invoke(null, (int) homeGetter.invoke(town));
                return territories.get(id);
            } catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
    }

    // ---------------------------------------------------------------- export for NodesMap

    private static String exportJson(InfluenceMath.Result r, Snapshot snap, long at) {
        Map<String, Object> towns = new TreeMap<>();
        for (InfluenceMath.TownData town : snap.towns.values()) {
            Map<String, Integer> inf = r.influences().get(town.name());
            if (inf == null) continue;
            List<Map<String, Object>> list = new ArrayList<>();
            inf.forEach((nation, value) -> list.add(Map.of("nation", nation, "value", value)));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("nation", town.nation());
            row.put("sphere", r.sphere().get(town.name()));
            row.put("foreign", r.isForeign(town.name(), town.nation()));
            row.put("influences", list);
            towns.put(town.name(), row);
        }
        Map<String, Object> nations = new TreeMap<>();
        for (String nation : snap.nations.keySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("foreignTowns", r.foreignTowns().getOrDefault(nation, Set.of()));
            row.put("lostTowns", lostTowns(r, snap, nation));
            row.put("sphereTowns", sphereTowns(r, nation).size());
            nations.put(nation, row);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("generatedAt", at);
        root.put("towns", towns);
        root.put("nations", nations);
        return new GsonBuilder().serializeNulls().create().toJson(root);
    }

    private void writeExport(String json) {
        try {
            Files.createDirectories(exportFile.getParent());
            Path temp = Files.createTempFile(exportFile.getParent(), "influence-", ".tmp");
            try {
                Files.writeString(temp, json, StandardCharsets.UTF_8);
                try {
                    Files.move(temp, exportFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, exportFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Could not write influence.json for the map", e);
        }
    }

    private static Set<String> sphereTowns(InfluenceMath.Result r, String nation) {
        Set<String> out = new TreeSet<>();
        r.sphere().forEach((town, top) -> { if (top.equals(nation)) out.add(town); });
        return out;
    }

    private static Set<String> lostTowns(InfluenceMath.Result r, Snapshot snap, String nation) {
        Set<String> out = new TreeSet<>();
        for (InfluenceMath.TownData t : snap.towns.values())
            if (nation.equals(t.nation()) && r.isForeign(t.name(), nation)) out.add(t.name());
        return out;
    }

    // ---------------------------------------------------------------- public read API for other plugins

    /** Nation whose sphere the town is in, or null if unknown or not yet calculated. */
    public static String sphereOf(String townName) {
        InfluenceSystem s = instance;
        return s == null || s.result == null ? null : s.result.sphere().get(townName);
    }

    /** Nation -> influence on the town, strongest first. Empty if unknown. */
    public static Map<String, Integer> influencesOn(String townName) {
        InfluenceSystem s = instance;
        return s == null || s.result == null ? Map.of() : s.result.influences().getOrDefault(townName, Map.of());
    }

    // ---------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "town", "t" -> showTown(sender, args.length > 1 ? join(args, 1) : null);
            case "nation", "n" -> showNation(sender, args.length > 1 ? join(args, 1) : null);
            case "recalculate", "recalc" -> {
                if (!admin(sender)) return true;
                if (!settings.enabled()) Message.INSTANCE.error(sender, "Influence is disabled in config.yml.");
                else if (!recalculate(sender)) Message.INSTANCE.error(sender, "A recalculation is already running.");
            }
            case "reload" -> {
                if (!admin(sender)) return true;
                plugin.reloadConfig();
                settings = readSettings(plugin);
                schedule(20L);
                Message.INSTANCE.print(sender, OK + "Reloaded influence settings" + (settings.enabled() ? "." : " (now disabled)."));
            }
            default -> help(sender);
        }
        return true;
    }

    private void help(CommandSender sender) {
        sender.sendMessage("§6[Influence] §fNation spheres of influence");
        sender.sendMessage("§e/influence town [name]§7 - nations influencing a town");
        sender.sendMessage("§e/influence nation [name]§7 - towns a nation has gained or lost");
        if (sender.hasPermission("nodes.influence.admin"))
            sender.sendMessage("§e/influence recalculate§7, §e/influence reload§7 - staff");
        sender.sendMessage("§7Also available as /nodes influence.");
    }

    private boolean admin(CommandSender sender) {
        if (sender.hasPermission("nodes.influence.admin")) return true;
        Message.INSTANCE.error(sender, "You do not have permission to do that.");
        return false;
    }

    private boolean ready(CommandSender sender) {
        if (result != null) return true;
        Message.INSTANCE.error(sender, settings.enabled()
                ? "Influence has not been calculated yet. It runs shortly after startup."
                : "Influence is disabled in config.yml.");
        return false;
    }

    private void showTown(CommandSender sender, String name) {
        if (!ready(sender)) return;
        Town town = name == null ? ownTown(sender) : findTown(name);
        if (town == null) {
            Message.INSTANCE.error(sender, name == null ? "You are not in a town. Use /influence town <name>." : "No town called " + name + ".");
            return;
        }
        Nation own = town.getNation();
        String ownName = own == null ? null : own.getName();
        Map<String, Integer> inf = result.influences().getOrDefault(town.getName(), Map.of());
        String sphere = result.sphere().get(town.getName());
        sender.sendMessage("§6[Influence] §e" + town.getName() + (ownName == null ? " §7(no nation)" : " §7(" + ownName + ")"));
        if (sphere == null) sender.sendMessage("§7No nation has any influence here.");
        else if (sphere.equals(ownName)) sender.sendMessage("§fIn its own nation's sphere.");
        else sender.sendMessage("§fIn §e" + sphere + "§f's sphere of influence.");
        int shown = 0;
        for (var e : inf.entrySet()) {
            if (shown++ == 8) break;
            sender.sendMessage("§7 - §f" + e.getKey() + "§7: §e" + e.getValue());
        }
        footer(sender);
    }

    private void showNation(CommandSender sender, String name) {
        if (!ready(sender)) return;
        Nation nation = name == null ? ownNation(sender) : findNation(name);
        if (nation == null) {
            Message.INSTANCE.error(sender, name == null ? "You are not in a nation. Use /influence nation <name>." : "No nation called " + name + ".");
            return;
        }
        String n = nation.getName();
        Set<String> gained = result.foreignTowns().getOrDefault(n, Set.of());
        Set<String> lost = new TreeSet<>();
        for (Town t : nation.getTowns()) {
            String top = result.sphere().get(t.getName());
            if (top != null && !top.equals(n)) lost.add(t.getName() + " → " + top);
        }
        int own = nation.getTowns().size() - lost.size();
        sender.sendMessage("§6[Influence] §e" + n + "§f's sphere: §e" + (own + gained.size()) + "§f towns");
        sender.sendMessage("§7 Own towns kept: §f" + own);
        sender.sendMessage("§7 Foreign towns gained: §f" + (gained.isEmpty() ? "none" : String.join(", ", gained)));
        sender.sendMessage("§7 Own towns lost: §f" + (lost.isEmpty() ? "none" : String.join(", ", lost)));
        footer(sender);
    }

    private void footer(CommandSender sender) {
        long minutes = (System.currentTimeMillis() - calculatedAt) / 60000;
        sender.sendMessage("§8Updated " + (minutes == 0 ? "just now" : minutes + " min ago") + ", every " + settings.intervalMinutes() + " min.");
    }

    private static Town ownTown(CommandSender sender) {
        if (!(sender instanceof Player p)) return null;
        Resident r = Nodes.INSTANCE.getResident(p);
        return r == null ? null : r.getTown();
    }

    private static Nation ownNation(CommandSender sender) {
        if (!(sender instanceof Player p)) return null;
        Resident r = Nodes.INSTANCE.getResident(p);
        return r == null ? null : r.getNation();
    }

    private static Town findTown(String name) {
        for (Town t : Nodes.INSTANCE.getTowns$nodes().values()) if (t.getName().equalsIgnoreCase(name)) return t;
        return null;
    }

    private static Nation findNation(String name) {
        for (Nation n : Nodes.INSTANCE.getNations$nodes().values()) if (n.getName().equalsIgnoreCase(name)) return n;
        return null;
    }

    private static String join(String[] args, int from) {
        return String.join(" ", Arrays.copyOfRange(args, from, args.length));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.addAll(List.of("town", "nation"));
            if (sender.hasPermission("nodes.influence.admin")) options.addAll(List.of("recalculate", "reload"));
        } else if (args.length == 2 && args[0].toLowerCase(Locale.ROOT).startsWith("t")) {
            for (Town t : Nodes.INSTANCE.getTowns$nodes().values()) options.add(t.getName());
        } else if (args.length == 2 && args[0].toLowerCase(Locale.ROOT).startsWith("n")) {
            for (Nation n : Nodes.INSTANCE.getNations$nodes().values()) options.add(n.getName());
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(o -> !o.toLowerCase(Locale.ROOT).startsWith(prefix));
        return options;
    }

    /** Adds {@code /nodes influence ...} to the core's /nodes command, passing everything else through. */
    private static final class NodesBridge implements CommandExecutor, TabCompleter {
        private final PluginCommand command;
        private final CommandExecutor previous;
        private final TabCompleter previousTab;
        private final InfluenceSystem system;

        private NodesBridge(PluginCommand command, InfluenceSystem system) {
            this.command = command;
            this.previous = command.getExecutor();
            this.previousTab = command.getTabCompleter();
            this.system = system;
        }

        static NodesBridge install(JavaPlugin owner, InfluenceSystem system) {
            PluginCommand command = owner.getCommand("nodes");
            if (command == null) return null;
            NodesBridge bridge = new NodesBridge(command, system);
            command.setExecutor(bridge);
            command.setTabCompleter(bridge);
            return bridge;
        }

        void uninstall() {
            if (command.getExecutor() == this) command.setExecutor(previous);
            if (command.getTabCompleter() == this) command.setTabCompleter(previousTab);
        }

        private static boolean ours(String[] args) {
            return args.length > 0 && (args[0].equalsIgnoreCase("influence") || args[0].equalsIgnoreCase("soi"));
        }

        @Override
        public boolean onCommand(CommandSender sender, Command ignored, String label, String[] args) {
            if (!ours(args)) {
                boolean handled = previous.onCommand(sender, command, label, args);
                if (args.length == 0 || (args.length == 1 && args[0].equalsIgnoreCase("help")))
                    sender.sendMessage("§6[Influence] §fUse §e/nodes influence§f for nation spheres of influence.");
                return handled;
            }
            if (!sender.hasPermission("nodes.command.influence")) {
                Message.INSTANCE.error(sender, "You do not have permission to use influence commands.");
                return true;
            }
            return system.onCommand(sender, command, "influence", Arrays.copyOfRange(args, 1, args.length));
        }

        @Override
        public List<String> onTabComplete(CommandSender sender, Command ignored, String alias, String[] args) {
            if (ours(args) && args.length > 1)
                return system.onTabComplete(sender, command, "influence", Arrays.copyOfRange(args, 1, args.length));
            List<String> base = previousTab == null ? null : previousTab.onTabComplete(sender, command, alias, args);
            List<String> out = base == null ? new ArrayList<>() : new ArrayList<>(base);
            if (args.length == 1 && "influence".startsWith(args[0].toLowerCase(Locale.ROOT)) && !out.contains("influence"))
                out.add("influence");
            return out;
        }
    }
}
