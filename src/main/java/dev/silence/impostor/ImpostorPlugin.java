package dev.silence.impostor;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Comparator;

public class ImpostorPlugin extends JavaPlugin implements Listener {
    enum Role { INNOCENT, DETECTIVE, IMPOSTOR, MEDIC, HERO }
    record Saved(ItemStack[] items, Location loc, GameMode mode, PlayerProfile profile) {}

    static final int SIZE = 500, GAME_SECONDS = 600;
    final Set<UUID> lobby = new LinkedHashSet<>();
    final Map<UUID, Role> roles = new HashMap<>();
    final Map<UUID, String> names = new HashMap<>();
    final Map<UUID, Saved> saved = new HashMap<>();
    final Set<UUID> dead = ConcurrentHashMap.newKeySet();
    final Map<UUID, ArmorStand> bodies = new HashMap<>();
    final Map<Location, BlockState> changed = new LinkedHashMap<>();
    final Set<Entity> spawned = new HashSet<>();
    final Map<UUID, Long> knifeCd = new HashMap<>(), shiftCd = new HashMap<>(), shiftEnd = new HashMap<>();
    final Map<UUID, Integer> pick = new HashMap<>();
    Location center;
    boolean running, reviveUsed;
    UUID shifter;
    int timeLeft;
    String reveal = "";
    long revealEnd;

    @Override public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::tick, 20, 20);
    }

    @Override public void onDisable() { if (running) end("Game stopped."); }

    @Override public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (!(s instanceof Player p) || a.length == 0) return false;
        if (a[0].equalsIgnoreCase("join")) {
            if (running) { msg(p, "Game already running."); return true; }
            lobby.add(p.getUniqueId());
            Bukkit.broadcast(text(p.getName() + " joined (" + lobby.size() + ")"));
            return true;
        }
        if (!p.isOp()) { msg(p, "OP only."); return true; }
        if (a[0].equalsIgnoreCase("stop")) { if (running) end("Game stopped."); return true; }
        if (a.length < 2 || !a[1].matches("[1-5]")) { msg(p, "Use: /mafia setup|start <1-5>"); return true; }
        if (a[0].equalsIgnoreCase("setup")) {
            getConfig().set("arenas." + a[1], p.getLocation());
            saveConfig();
            msg(p, "Arena " + a[1] + " set here.");
        } else if (a[0].equalsIgnoreCase("start")) start(p, a[1]);
        else return false;
        return true;
    }

    void start(Player sender, String id) {
        Location loc = getConfig().getLocation("arenas." + id);
        List<Player> players = new ArrayList<>();
        for (UUID u : lobby) { Player p = Bukkit.getPlayer(u); if (p != null) players.add(p); }
        if (running || loc == null || players.size() < 3) { msg(sender, "Need a set arena, 3+ joined players and no running game."); return; }
        center = loc; running = true; reviveUsed = false; timeLeft = GAME_SECONDS; shifter = null; revealEnd = 0;
        Collections.shuffle(players);
        List<Role> deck = new ArrayList<>(players.size() >= 5
                ? List.of(Role.IMPOSTOR, Role.IMPOSTOR, Role.DETECTIVE, Role.MEDIC, Role.HERO)
                : List.of(Role.IMPOSTOR, Role.DETECTIVE, Role.MEDIC));
        WorldBorder border = Bukkit.createWorldBorder();
        border.setCenter(center); border.setSize(SIZE);
        for (int i = 0; i < players.size(); i++) {
            Player p = players.get(i);
            UUID u = p.getUniqueId();
            Role r = i < deck.size() ? deck.get(i) : Role.INNOCENT;
            roles.put(u, r); names.put(u, p.getName());
            saved.put(u, new Saved(p.getInventory().getContents().clone(), p.getLocation(), p.getGameMode(), p.getPlayerProfile()));
            if (r == Role.IMPOSTOR && shifter == null) shifter = u;
            p.teleport(center); p.setWorldBorder(border); p.setGameMode(GameMode.SURVIVAL);
            p.setHealth(p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue());
            p.setFoodLevel(20);
            kit(p, false);
            msg(p, "You are the " + r + "!");
        }
        for (Player p : players) if (roles.get(p.getUniqueId()) == Role.IMPOSTOR)
            for (Player o : players) if (o != p && roles.get(o.getUniqueId()) == Role.IMPOSTOR) msg(p, "Your partner: " + o.getName());
    }

    void kit(Player p, boolean revived) {
        p.getInventory().clear();
        switch (roles.get(p.getUniqueId())) {
            case IMPOSTOR -> {
                p.getInventory().addItem(item(Material.NETHERITE_SWORD, "Impostor Knife"));
                if (p.getUniqueId().equals(shifter)) p.getInventory().addItem(item(Material.ECHO_SHARD, "Shapeshifter"));
            }
            case DETECTIVE -> {
                p.getInventory().addItem(item(Material.BOW, "Detective Bow"));
                if (!revived) p.getInventory().addItem(new ItemStack(Material.ARROW, 1));
            }
            case HERO -> p.getInventory().addItem(item(Material.IRON_SWORD, "Hero Sword"), item(Material.COMPASS, "Tracker"));
            default -> {}
        }
    }

    ItemStack item(Material m, String name) {
        ItemStack i = new ItemStack(m);
        ItemMeta meta = i.getItemMeta();
        meta.displayName(Component.text(name, NamedTextColor.GOLD));
        meta.setUnbreakable(true);
        i.setItemMeta(meta);
        return i;
    }

    boolean holds(Player p, Material m) { return p.getInventory().getItemInMainHand().getType() == m; }
    boolean playing(Player p) { return running && roles.containsKey(p.getUniqueId()); }
    boolean alive(Player p) { return playing(p) && !dead.contains(p.getUniqueId()); }
    Component text(String s) { return Component.text(s, NamedTextColor.YELLOW); }
    void msg(Player p, String s) { p.sendMessage(text(s)); }

    void tick() {
        if (!running) return;
        long now = System.currentTimeMillis();
        for (UUID u : new ArrayList<>(shiftEnd.keySet())) if (now > shiftEnd.get(u)) unshift(u);
        for (UUID u : roles.keySet()) {
            Player p = Bukkit.getPlayer(u);
            if (p == null) continue;
            String bar = "Time " + timeLeft / 60 + ":" + String.format("%02d", timeLeft % 60);
            if (roles.get(u) == Role.HERO && alive(p)) {
                double best = -1;
                for (UUID o : roles.keySet()) {
                    Player imp = Bukkit.getPlayer(o);
                    if (imp == null || roles.get(o) != Role.IMPOSTOR || !alive(imp) || imp.getWorld() != p.getWorld()) continue;
                    double d = p.getLocation().distance(imp.getLocation());
                    if (best < 0 || d < best) best = d;
                }
                if (best >= 0) bar += " | Impostor: " + (int) best + " blocks";
            }
            if (now < revealEnd) bar += " | " + reveal;
            p.sendActionBar(text(bar));
        }
        if (--timeLeft <= 0) end("Time's up! Innocents survived, good guys win!");
    }

    void kill(Player p) {
        UUID u = p.getUniqueId();
        unshift(u);
        dead.add(u);
        Location loc = p.getLocation();
        bodies.put(u, loc.getWorld().spawn(loc, ArmorStand.class, a -> {
            a.customName(Component.text("☠ " + names.get(u), NamedTextColor.RED));
            a.setCustomNameVisible(true);
            a.setInvulnerable(true);
            a.setGravity(false);
            a.setArms(true);
            ItemStack head = new ItemStack(Material.PLAYER_HEAD);
            SkullMeta m = (SkullMeta) head.getItemMeta();
            m.setPlayerProfile(saved.get(u).profile());
            head.setItemMeta(m);
            a.getEquipment().setHelmet(head);
        }));
        p.getInventory().clear();
        p.setGameMode(GameMode.SPECTATOR);
        msg(p, "You died.");
        checkWin();
    }

    void checkWin() {
        long imps = roles.keySet().stream().filter(u -> !dead.contains(u) && roles.get(u) == Role.IMPOSTOR).count();
        long good = roles.keySet().stream().filter(u -> !dead.contains(u) && roles.get(u) != Role.IMPOSTOR).count();
        if (imps == 0) end("Impostors are gone, good guys win!");
        else if (good == 0) end("Impostors win!");
    }

    void restore(Player p) {
        Saved s = saved.remove(p.getUniqueId());
        if (s == null) return;
        p.setPlayerProfile(s.profile());
        p.getInventory().setContents(s.items());
        p.setGameMode(s.mode());
        p.setWorldBorder(null);
        p.teleport(s.loc());
    }

    void end(String result) {
        running = false;
        Bukkit.broadcast(text(result));
        roles.forEach((u, r) -> Bukkit.broadcast(text(names.get(u) + " was " + r)));
        for (UUID u : roles.keySet()) { Player p = Bukkit.getPlayer(u); if (p != null) restore(p); }
        bodies.values().forEach(Entity::remove);
        spawned.forEach(Entity::remove);
        List<BlockState> states = new ArrayList<>(changed.values());
        states.sort(Comparator.comparingInt(BlockState::getY));
        states.forEach(b -> b.update(true, false));
        roles.clear(); names.clear(); saved.clear(); dead.clear(); bodies.clear(); changed.clear(); spawned.clear();
        knifeCd.clear(); shiftCd.clear(); shiftEnd.clear(); pick.clear(); lobby.clear();
    }

    @EventHandler public void damage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p) || !playing(p)) return;
        if (dead.contains(p.getUniqueId())) { e.setCancelled(true); return; }
        if (e instanceof EntityDamageByEntityEvent by) {
            if (by.getDamager() instanceof Arrow arrow && arrow.getShooter() instanceof Player d && alive(d)
                    && roles.get(d.getUniqueId()) == Role.DETECTIVE) {
                e.setCancelled(true);
                arrow.remove();
                reveal = names.get(p.getUniqueId()) + " is " + roles.get(p.getUniqueId());
                revealEnd = System.currentTimeMillis() + 30000;
                Bukkit.broadcast(text(reveal));
                return;
            }
            if (by.getDamager() instanceof Player d) {
                if (!alive(d)) { e.setCancelled(true); return; }
                Role r = roles.get(d.getUniqueId());
                if (r == Role.IMPOSTOR && holds(d, Material.NETHERITE_SWORD) && roles.get(p.getUniqueId()) != Role.IMPOSTOR) {
                    e.setCancelled(true);
                    long now = System.currentTimeMillis();
                    if (now < knifeCd.getOrDefault(d.getUniqueId(), 0L)) { msg(d, "Knife on cooldown."); return; }
                    knifeCd.put(d.getUniqueId(), now + 30000);
                    kill(p);
                    return;
                }
                if (!(r == Role.HERO && holds(d, Material.IRON_SWORD) && roles.get(p.getUniqueId()) == Role.IMPOSTOR)) {
                    e.setCancelled(true);
                    return;
                }
            }
        }
        if (e.getFinalDamage() >= p.getHealth()) { e.setCancelled(true); kill(p); }
    }

    @EventHandler public void revive(PlayerInteractAtEntityEvent e) {
        Player m = e.getPlayer();
        if (!alive(m) || !bodies.containsValue(e.getRightClicked())) return;
        e.setCancelled(true);
        if (roles.get(m.getUniqueId()) != Role.MEDIC || reviveUsed) return;
        for (var entry : bodies.entrySet()) {
            if (!entry.getValue().equals(e.getRightClicked())) continue;
            Player p = Bukkit.getPlayer(entry.getKey());
            if (p == null) return;
            reviveUsed = true;
            dead.remove(entry.getKey());
            p.teleport(entry.getValue().getLocation());
            p.setGameMode(GameMode.SURVIVAL);
            p.setHealth(10);
            kit(p, true);
            entry.getValue().remove();
            bodies.remove(entry.getKey());
            msg(p, "The medic revived you!");
            return;
        }
    }

    @EventHandler public void armor(PlayerArmorStandManipulateEvent e) {
        if (bodies.containsValue(e.getRightClicked())) e.setCancelled(true);
    }

    @EventHandler public void use(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        if (!alive(p)) return;
        Block b = e.getClickedBlock();
        if (b != null) saveAround(b);
        if (e.getHand() != org.bukkit.inventory.EquipmentSlot.HAND || !e.getAction().isRightClick()) return;
        UUID u = p.getUniqueId();
        if (!u.equals(shifter) || !holds(p, Material.ECHO_SHARD)) return;
        List<Player> targets = new ArrayList<>();
        for (UUID o : roles.keySet()) { Player t = Bukkit.getPlayer(o); if (t != null && !o.equals(u) && alive(t)) targets.add(t); }
        if (targets.isEmpty()) return;
        int i = pick.getOrDefault(u, 0) % targets.size();
        if (!p.isSneaking()) {
            i = (i + 1) % targets.size();
            pick.put(u, i);
            msg(p, "Selected " + names.get(targets.get(i).getUniqueId()) + " (sneak + right-click to shift)");
            return;
        }
        long now = System.currentTimeMillis();
        if (now < shiftCd.getOrDefault(u, 0L)) { msg(p, "Shapeshift on cooldown."); return; }
        Player t = targets.get(i);
        PlayerProfile fake = Bukkit.createProfile(u, names.get(t.getUniqueId()));
        fake.setProperties(saved.get(t.getUniqueId()).profile().getProperties());
        p.setPlayerProfile(fake);
        shiftCd.put(u, now + 120000);
        shiftEnd.put(u, now + 30000);
    }

    void unshift(UUID u) {
        if (shiftEnd.remove(u) == null) return;
        Player p = Bukkit.getPlayer(u);
        if (p != null) p.setPlayerProfile(saved.get(u).profile());
    }

    @EventHandler public void quit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID u = p.getUniqueId();
        lobby.remove(u);
        if (!playing(p)) return;
        unshift(u);
        restore(p);
        ArmorStand body = bodies.remove(u);
        if (body != null) body.remove();
        roles.remove(u);
        dead.remove(u);
        checkWin();
    }

    @EventHandler public void drop(PlayerDropItemEvent e) { if (playing(e.getPlayer())) e.setCancelled(true); }

    @EventHandler public void chat(AsyncChatEvent e) {
        if (dead.contains(e.getPlayer().getUniqueId()))
            e.viewers().removeIf(v -> v instanceof Player p && !dead.contains(p.getUniqueId()));
    }

    @EventHandler public void move(PlayerMoveEvent e) {
        if (alive(e.getPlayer()) && !inArena(e.getTo())) e.setCancelled(true);
    }

    boolean inArena(Location l) {
        return center != null && l.getWorld() == center.getWorld()
                && Math.abs(l.getX() - center.getX()) <= SIZE / 2.0
                && Math.abs(l.getZ() - center.getZ()) <= SIZE / 2.0;
    }

    // map reset: remember each block's original state before it changes
    void save(Block b) {
        if (running && inArena(b.getLocation())) changed.putIfAbsent(b.getLocation(), b.getState());
    }

    void saveAround(Block b) {
        save(b);
        for (BlockFace f : new BlockFace[]{BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST})
            save(b.getRelative(f));
    }

    @EventHandler(ignoreCancelled = true) public void on(BlockBreakEvent e) { saveAround(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(BlockPlaceEvent e) {
        if (running && inArena(e.getBlock().getLocation()))
            changed.putIfAbsent(e.getBlock().getLocation(), e.getBlockReplacedState());
    }
    @EventHandler(ignoreCancelled = true) public void on(BlockExplodeEvent e) { e.blockList().forEach(this::saveAround); }
    @EventHandler(ignoreCancelled = true) public void on(EntityExplodeEvent e) { e.blockList().forEach(this::saveAround); }
    @EventHandler(ignoreCancelled = true) public void on(BlockBurnEvent e) { saveAround(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(BlockFadeEvent e) { save(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(BlockFormEvent e) { save(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(BlockSpreadEvent e) { save(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(LeavesDecayEvent e) { save(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(BlockFromToEvent e) { save(e.getToBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(EntityChangeBlockEvent e) { save(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(PlayerBucketEmptyEvent e) { save(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(PlayerBucketFillEvent e) { save(e.getBlock()); }
    @EventHandler(ignoreCancelled = true) public void on(StructureGrowEvent e) { e.getBlocks().forEach(s -> save(s.getBlock())); }
    @EventHandler(ignoreCancelled = true) public void on(BlockPistonExtendEvent e) { piston(e.getBlock(), e.getBlocks(), e.getDirection()); }
    @EventHandler(ignoreCancelled = true) public void on(BlockPistonRetractEvent e) { piston(e.getBlock(), e.getBlocks(), e.getDirection()); }

    void piston(Block base, List<Block> moved, BlockFace dir) {
        saveAround(base);
        moved.forEach(this::saveAround);
    }

    @EventHandler(ignoreCancelled = true) public void on(EntitySpawnEvent e) {
        if (running && !(e.getEntity() instanceof ArmorStand) && inArena(e.getLocation())) spawned.add(e.getEntity());
    }
}
