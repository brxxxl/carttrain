package carttrain;

import static carttrain.Lang.both;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.MinecartFurnace;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Input;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftMinecart;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInputEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

public final class CartTrain extends JavaPlugin implements Listener {
    double maxSpeed;
    private int maxCars;
    private final Map<ServerLevel, Rails> worlds = new HashMap<>();
    private final Map<UUID, Train> trains = new HashMap<>();
    private final Map<AbstractMinecart, Train> byCart = new HashMap<>();
    /** Saved trains of which only some carts are loaded so far. */
    private final Map<UUID, Map<Integer, AbstractMinecart>> waiting = new HashMap<>();
    private final Map<UUID, UUID> picked = new HashMap<>();
    private final Map<UUID, Input> keys = new HashMap<>();
    private final Map<World, Set<Long>> tickets = new HashMap<>();
    private final NamespacedKey kId = new NamespacedKey(this, "train"), kPlace = new NamespacedKey(this, "place"),
        kSize = new NamespacedKey(this, "size"), kRun = new NamespacedKey(this, "running"), kBurn = new NamespacedKey(this, "burn"),
        kWant = new NamespacedKey(this, "want"), kAuto = new NamespacedKey(this, "auto");
    private int tick;

    static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        maxSpeed = getConfig().getDouble("max-speed", 36) / 20;
        maxCars = getConfig().getInt("max-cars", 12);
        Train.brake = getConfig().getDouble("brake", 6) / 400;
        Train.curve = getConfig().getDouble("curve-speed", 20) / 20;
        Train.fuelUse = getConfig().getDouble("fuel-use", 1);
        getServer().getPluginManager().registerEvents(this, this);
        for (World w : Bukkit.getWorlds()) for (Minecart m : w.getEntitiesByClass(Minecart.class)) remember(m);
        for (String s : getConfig().getStringList("running-at")) {  // trains that were under way when the server stopped
            String[] p = s.split(",");
            World w = Bukkit.getWorld(p[0]);
            if (w != null) for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) hold(w, key(Integer.parseInt(p[1]) + x, Integer.parseInt(p[2]) + z));
        }
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 1, 1);
    }

    @Override
    public void onDisable() {
        List<String> running = new ArrayList<>();
        for (Train t : trains.values()) {
            save(t);
            t.letGo();
            if (t.running) for (AbstractMinecart c : t.cars)
                running.add(c.level().getWorld().getName() + "," + (c.blockPosition().getX() >> 4) + "," + (c.blockPosition().getZ() >> 4));
            for (AbstractMinecart c : t.cars) Coupled.release(c);
        }
        getConfig().set("running-at", new ArrayList<>(new HashSet<>(running)));
        saveConfig();
    }

    private Rails rails(AbstractMinecart c) { return worlds.computeIfAbsent((ServerLevel) c.level(), Rails::new); }

    static AbstractMinecart handle(Entity e) { return e instanceof CraftMinecart m ? (AbstractMinecart) m.getHandle() : null; }

    // ---- every tick ----

    private void tick() {
        tick++;
        if (tick % 10 == 0) assembleWaiting();
        for (Train t : new ArrayList<>(trains.values())) check(t);
        for (Rails r : worlds.values()) r.taken.clear();
        if (trains.isEmpty()) {
            if (!tickets.isEmpty() && tick > 600) keepChunks();
            return;
        }
        for (Map.Entry<ServerLevel, Rails> e : worlds.entrySet()) {
            boolean moving = false;
            for (Train t : trains.values()) moving |= t.rails == e.getValue() && (t.speed > 0 || t.running);
            if (!moving) continue;
            for (Minecart m : e.getKey().getWorld().getEntitiesByClass(Minecart.class)) {
                AbstractMinecart c = handle(m);
                if (byCart.containsKey(c)) continue;
                BlockPos p = c.blockPosition();
                e.getValue().taken.put(p, null);
                e.getValue().taken.put(p.below(), null);
            }
        }
        for (Train t : trains.values()) for (BlockPos p : t.body()) t.rails.taken.put(p, t);
        for (Train t : new ArrayList<>(trains.values())) {
            for (Player p : t.riders()) {
                Input in = keys.get(p.getUniqueId());
                if (in == null) continue;
                if (t.complete() && in.isForward() != in.isBackward()) t.gas = in.isForward() ? 1 : -1;
                if (in.isForward() && !t.complete()) t.go(look(p));
                if (in.isBackward() && !t.complete()) t.speed = Math.max(0, t.speed - Train.brake);
            }
            t.tick(this);
        }
        if (tick % 10 == 0) keepChunks();
    }

    private void check(Train t) {
        for (AbstractMinecart c : t.cars) {
            var gone = c.getRemovalReason();
            if (gone == null) continue;
            if (gone.shouldDestroy()) {
                split(t, c, null);
            } else {  // its chunk went to sleep: the others wait for it
                save(t);
                drop(t, false);
                for (AbstractMinecart o : t.cars) if (o.getRemovalReason() == null) remember(o.getBukkitEntity());
            }
            return;
        }
        if (tick % 10 == 0 && !t.onRails()) split(t, null, null);
    }

    private void keepChunks() {
        Map<World, Set<Long>> want = new HashMap<>();
        for (Train t : trains.values()) {
            Set<Long> c = t.chunks();
            if (!c.isEmpty()) want.computeIfAbsent(t.rails.level.getWorld(), w -> new HashSet<>()).addAll(c);
        }
        if (tick > 600 || !trains.isEmpty()) for (Map.Entry<World, Set<Long>> e : tickets.entrySet()) {
            Set<Long> w = want.getOrDefault(e.getKey(), Set.of());
            e.getValue().removeIf(k -> {
                if (w.contains(k) || tick < 600 && waiting.size() > 0) return false;
                e.getKey().removePluginChunkTicket((int) (k >> 32), (int) (long) k, this);
                return true;
            });
        }
        for (Map.Entry<World, Set<Long>> e : want.entrySet()) for (long k : e.getValue()) hold(e.getKey(), k);
    }

    private void hold(World w, long k) {
        if (!tickets.computeIfAbsent(w, x -> new HashSet<>()).add(k)) return;
        int x = (int) (k >> 32), z = (int) k;
        w.getChunkAtAsync(x, z, false).thenAccept(c -> {
            if (c == null || !isEnabled()) return;
            if (tickets.getOrDefault(w, Set.of()).contains(k)) w.addPluginChunkTicket(x, z, this);
        });
    }

    // ---- trains made, saved and undone ----

    void save(Train t) {
        for (int i = 0; i < t.cars.size(); i++) {
            PersistentDataContainer d = t.cars.get(i).getBukkitEntity().getPersistentDataContainer();
            d.set(kId, PersistentDataType.STRING, t.id.toString());
            d.set(kPlace, PersistentDataType.INTEGER, i);
            d.set(kSize, PersistentDataType.INTEGER, t.cars.size());
            d.set(kRun, PersistentDataType.BOOLEAN, t.running);
            d.set(kBurn, PersistentDataType.INTEGER, (int) t.burn);
            d.set(kWant, PersistentDataType.DOUBLE, t.want);
            d.set(kAuto, PersistentDataType.DOUBLE, t.auto);
        }
    }

    private void remember(Entity e) {
        AbstractMinecart c = handle(e);
        if (c == null || byCart.containsKey(c)) return;
        String id = e.getPersistentDataContainer().get(kId, PersistentDataType.STRING);
        if (id == null) return;
        Coupled.hold(c);
        waiting.computeIfAbsent(UUID.fromString(id), k -> new HashMap<>()).put(e.getPersistentDataContainer().getOrDefault(kPlace, PersistentDataType.INTEGER, 0), c);
    }

    private void assembleWaiting() {
        for (UUID id : new ArrayList<>(waiting.keySet())) {
            Map<Integer, AbstractMinecart> have = waiting.get(id);
            have.values().removeIf(AbstractMinecart::isRemoved);
            if (have.isEmpty()) {
                waiting.remove(id);
                continue;
            }
            PersistentDataContainer d = have.values().iterator().next().getBukkitEntity().getPersistentDataContainer();
            int size = d.getOrDefault(kSize, PersistentDataType.INTEGER, 0);
            if (have.size() < size) continue;
            List<AbstractMinecart> cars = new ArrayList<>();
            for (int i = 0; i < size; i++) cars.add(have.get(i));
            Train t = null;
            try {
                if (!cars.contains(null)) t = Train.of(id, rails(cars.get(0)), cars);
            } catch (Rails.NotLoaded e) {
                continue;
            }
            waiting.remove(id);
            if (t == null) {
                for (AbstractMinecart c : have.values()) forget(c);
                getLogger().warning("train " + id + " does not fit its track any more: carts let loose");
                continue;
            }
            t.running = d.getOrDefault(kRun, PersistentDataType.BOOLEAN, false);
            t.burn = d.getOrDefault(kBurn, PersistentDataType.INTEGER, 0);
            t.want = d.getOrDefault(kWant, PersistentDataType.DOUBLE, maxSpeed);
            t.auto = d.getOrDefault(kAuto, PersistentDataType.DOUBLE, 1.0);
            add(t);
        }
    }

    private void add(Train t) {
        trains.put(t.id, t);
        for (AbstractMinecart c : t.cars) {
            byCart.put(c, t);
            Coupled.hold(c);
        }
        save(t);
    }

    private void forget(AbstractMinecart c) {
        PersistentDataContainer d = c.getBukkitEntity().getPersistentDataContainer();
        for (NamespacedKey k : List.of(kId, kPlace, kSize, kRun, kBurn, kWant, kAuto)) d.remove(k);
        Coupled.release(c);
        if (c.getBukkitEntity() instanceof Minecart m) Train.bare(m);
    }

    private void drop(Train t, boolean forGood) {
        trains.remove(t.id);
        t.letGo();
        for (AbstractMinecart c : t.cars) {
            byCart.remove(c);
            if (forGood) forget(c);
        }
    }

    /** Takes one cart out (or, with null, undoes the whole train) and gives the chains back. */
    private void split(Train t, AbstractMinecart out, Player who) {
        drop(t, true);
        int at = out == null ? -1 : t.cars.indexOf(out);
        int links = out == null ? t.cars.size() - 1 : (at > 0 ? 1 : 0) + (at < t.cars.size() - 1 ? 1 : 0);
        AbstractMinecart where = out != null ? out : t.cars.get(0);
        if (links > 0 && (who == null || who.getGameMode() != GameMode.CREATIVE))
            where.level().getWorld().dropItem(where.getBukkitEntity().getLocation().add(0, 0.5, 0), new ItemStack(Material.IRON_CHAIN, links));
        if (out == null) return;
        for (List<AbstractMinecart> part : List.of(new ArrayList<>(t.cars.subList(0, at)), new ArrayList<>(t.cars.subList(at + 1, t.cars.size())))) {
            if (part.size() < 2) continue;
            Train n = Train.of(UUID.randomUUID(), t.rails, part);
            if (n == null) continue;
            n.running = t.running;
            n.speed = t.speed;
            n.burn = t.burn;
            n.want = t.want;
            n.auto = t.auto;
            add(n);
        }
    }

    private String couple(AbstractMinecart a, AbstractMinecart b) {
        if (a.level() != b.level()) return both("the carts are in different worlds", "os carrinhos estão em mundos diferentes");
        Train ta = byCart.get(a), tb = byCart.get(b);
        if (a == b || ta != null && ta == tb) return both("those are already together", "esses já estão juntos");
        for (Train t : new Train[]{ta, tb}) if (t != null && (t.speed > 0 || t.running)) return both("stop the train first", "pare o trem antes");
        List<AbstractMinecart> front = ta == null ? new ArrayList<>(List.of(a)) : new ArrayList<>(ta.cars);
        List<AbstractMinecart> rear = tb == null ? new ArrayList<>(List.of(b)) : new ArrayList<>(tb.cars);
        if (front.size() + rear.size() > maxCars) return both("the most is " + maxCars + " carts", "o máximo são " + maxCars + " carrinhos");
        if (front.get(0) == a && front.size() > 1) Collections.reverse(front);
        if (front.get(front.size() - 1) != a || rear.get(0) != b && rear.get(rear.size() - 1) != b) return both("link at the ends of the train", "ligue pelas pontas do trem");
        if (rear.get(0) != b) Collections.reverse(rear);
        front.addAll(rear);
        if (!(front.get(0) instanceof MinecartFurnace) && front.get(front.size() - 1) instanceof MinecartFurnace) Collections.reverse(front);
        Train t = Train.of(UUID.randomUUID(), rails(a), front);
        if (t == null) return both("they have to be on the same track, up to 4 blocks apart, with room to stretch", "precisam estar no mesmo trilho, a até 4 blocos, com espaço para esticar");
        for (Train old : new Train[]{ta, tb}) if (old != null) {
            t.burn += old.burn;
            t.auto = Math.min(t.auto, old.auto);
            drop(old, true);
        }
        add(t);
        return null;
    }

    // ---- players ----

    private static Vec3 look(Player p) {
        Vector v = p.getLocation().getDirection();
        return new Vec3(v.getX(), 0, v.getZ());
    }

    private static void tell(Player p, String text) { p.sendActionBar(Component.text(Lang.in(p, text))); }

    @EventHandler(ignoreCancelled = true)
    public void onClick(PlayerInteractEntityEvent e) {
        AbstractMinecart c = handle(e.getRightClicked());
        if (c == null) return;
        Player p = e.getPlayer();
        Train t = byCart.get(c);
        ItemStack item = p.getInventory().getItem(e.getHand());
        boolean chain = item.getType().name().endsWith("_CHAIN"), shears = item.getType() == Material.SHEARS;
        if (e.getHand() != EquipmentSlot.HAND) {
            if (chain || t != null && c instanceof MinecartFurnace) e.setCancelled(true);
            return;
        }
        if (chain) {
            e.setCancelled(true);
            UUID first = picked.remove(p.getUniqueId());
            AbstractMinecart a = first == null ? null : handle(Bukkit.getEntity(first));
            if (a == null || a == c || a.isRemoved()) {
                picked.put(p.getUniqueId(), c.getUUID());
                tell(p, both("Now click the cart next to it", "Agora clique no carrinho ao lado"));
                p.playSound(p, Sound.BLOCK_CHAIN_HIT, 1, 1);
                return;
            }
            String problem = couple(a, c);
            if (problem != null) {
                tell(p, both("Not linked: ", "Não ligou: ") + problem);
                return;
            }
            if (p.getGameMode() != GameMode.CREATIVE) item.subtract();
            var at = c.getBukkitEntity().getLocation().add(0, 0.6, 0);
            at.getWorld().playSound(at, Sound.BLOCK_CHAIN_PLACE, 1, 1);
            at.getWorld().spawnParticle(Particle.CRIT, at, 12, 0.3, 0.2, 0.3, 0.1);
            Train made = byCart.get(c);
            tell(p, both("Linked: ", "Ligado: ") + made.cars.size() + both(" carts", " carrinhos") + (made.complete() ? both(". Click the furnace to go", ". Clique na fornalha para andar")
                : made.engines() == 0 ? both(". It needs one with a furnace", ". Falta um com fornalha") : both(". It needs one with a chest", ". Falta um com baú")));
        } else if (shears && t != null) {
            e.setCancelled(true);
            split(t, c, p);
            p.playSound(p, Sound.ENTITY_SHEEP_SHEAR, 1, 1);
            tell(p, both("Cart let loose", "Carrinho solto"));
        } else if (t != null && c instanceof MinecartFurnace) {
            e.setCancelled(true);
            int fuel = Train.fuel(org.bukkit.craftbukkit.inventory.CraftItemStack.asNMSCopy(item));
            if (fuel > 0) {
                t.feed(fuel);
                if (p.getGameMode() != GameMode.CREATIVE) item.subtract();
                p.playSound(p, Sound.ITEM_FIRECHARGE_USE, 0.4f, 1.6f);
                tell(p, both("Fire for ", "Fornalha com fogo para ") + t.fireLeft(t.auto * maxSpeed) + both(" at the speed it runs on its own", " na velocidade em que ele anda sozinho"));
            } else if (p.isSneaking() || p.getCurrentInput().isSneak()) {
                t.faster(maxSpeed);
                tell(p, both("On its own it runs at ", "Sozinho ele anda a ") + Math.round(t.auto * maxSpeed * 20) + both(" blocks per second (", " blocos por segundo (") + Math.round(t.auto * 100) + "%)");
            } else if (!t.complete()) tell(p, both("Link a chest cart with coal in it", "Falta ligar um carrinho com baú, com carvão dentro"));
            else if (t.running) {
                t.stop();
                tell(p, both("Stopping", "Parando"));
            } else {
                Vec3 from = new Vec3(p.getX(), 0, p.getZ());
                t.start(new Vec3(c.getX(), 0, c.getZ()).subtract(from), maxSpeed);
                tell(p, t.burn > 0 || t.coal() > 0 ? both("Going", "Andando") : both("Put coal in the chest cart", "Ponha carvão no carrinho com baú"));
            }
            save(t);
        }
    }

    @EventHandler
    public void onKeys(PlayerInputEvent e) {
        Player p = e.getPlayer();
        Input old = keys.put(p.getUniqueId(), e.getInput()), now = e.getInput();
        Train t = p.getVehicle() == null ? null : byCart.get(handle(p.getVehicle()));
        if (t == null) return;
        if (now.isLeft() && (old == null || !old.isLeft())) t.turn(true);
        if (now.isRight() && (old == null || !old.isRight())) t.turn(false);
        if (now.isForward() && (old == null || !old.isForward()) && t.complete()) {
            t.go(look(p));
            t.gas = 1;
        }
        if (now.isBackward() && (old == null || !old.isBackward())) {
            if (t.complete()) t.gas = -1;
            else t.stop();
        }
    }

    /** The game takes away the cart of a player who leaves while riding: the train keeps it. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        keys.remove(p.getUniqueId());
        picked.remove(p.getUniqueId());
        if (p.getVehicle() != null && byCart.containsKey(handle(p.getVehicle()))) p.leaveVehicle();
    }

    @EventHandler
    public void onLoad(EntitiesLoadEvent e) { for (Entity x : e.getEntities()) remember(x); }

    @EventHandler
    public void onUnload(WorldUnloadEvent e) {
        ServerLevel l = ((CraftWorld) e.getWorld()).getHandle();
        for (Train t : new ArrayList<>(trains.values())) if (t.rails.level == l) {
            save(t);
            drop(t, false);
        }
        worlds.remove(l);
        tickets.remove(e.getWorld());
    }

    @Override
    public boolean onCommand(CommandSender who, Command cmd, String label, String[] a) {
        if (a.length > 0 && who.hasPermission("carttrain.admin")) {
            if (a[0].equals("list") || a[0].equals("lista")) {
                who.sendMessage(Lang.in(who, trains.size() + both(" trains, ", " trens, ") + waiting.size() + both(" incomplete, ", " incompletos, ") + tickets.values().stream().mapToInt(Set::size).sum() + both(" chunks held", " chunks presos")));
                for (Train t : trains.values()) who.sendMessage(Lang.in(who, t.toString()));
                return true;
            }
            if ((a[0].equals("speed") || a[0].equals("velocidade")) && a.length > 1) {
                try {
                    double v = Math.clamp(Double.parseDouble(a[1]), 4, 60);
                    maxSpeed = v / 20;
                    getConfig().set("max-speed", v);
                    saveConfig();
                    who.sendMessage(Lang.in(who, both("Top speed: " + v + " blocks per second", "Velocidade máxima: " + v + " blocos por segundo")));
                } catch (NumberFormatException e) {
                    who.sendMessage("/" + label + " " + a[0] + " 36");
                }
                return true;
            }
            if ((a[0].equals("curve") || a[0].equals("curva")) && a.length > 1) {
                try {
                    double v = Math.clamp(Double.parseDouble(a[1]), 4, 60);
                    Train.curve = v / 20;
                    getConfig().set("curve-speed", v);
                    saveConfig();
                    who.sendMessage(Lang.in(who, both("Speed in curves: up to " + v + " blocks per second", "Velocidade nas curvas: até " + v + " blocos por segundo")));
                } catch (NumberFormatException e) {
                    who.sendMessage("/" + label + " " + a[0] + " 20");
                }
                return true;
            }
            if ((a[0].equals("fuel") || a[0].equals("carvao") || a[0].equals("carvão")) && a.length > 1) {
                try {
                    double v = Math.clamp(Double.parseDouble(a[1]), 0, 50);
                    Train.fuelUse = v;
                    getConfig().set("fuel-use", v);
                    saveConfig();
                    long top = Math.round(80 / v / Math.max(0.25, Math.pow(maxSpeed / Train.ROLL, 1.5)));
                    who.sendMessage(Lang.in(who, v == 0 ? both("Trains burn no coal (they still need one to start)", "Os trens não gastam carvão (ainda precisam de um para ligar)")
                        : both("Coal use: " + v + " times. One coal lasts " + Math.round(80 / v) + " s at 8 blocks per second and " + top + " s at top speed, per furnace", "Gasto de carvão: " + v + " vez(es). Um carvão dura " + Math.round(80 / v) + " s a 8 blocos por segundo e " + top + " s na velocidade máxima, por fornalha")));
                } catch (NumberFormatException e) {
                    who.sendMessage("/" + label + " " + a[0] + " 1");
                }
                return true;
            }
            if ((a[0].equals("brake") || a[0].equals("freio")) && a.length > 1) {
                try {
                    double v = Math.clamp(Double.parseDouble(a[1]), 1, 40);
                    Train.brake = v / 400;
                    getConfig().set("brake", v);
                    saveConfig();
                    who.sendMessage(Lang.in(who, both("Brake: " + v + " blocks per second lost each second (lower = softer)", "Freio: " + v + " blocos por segundo, a cada segundo (menor = para mais devagar)")));
                } catch (NumberFormatException e) {
                    who.sendMessage("/" + label + " " + a[0] + " 6");
                }
                return true;
            }
        }
        who.sendMessage(Lang.in(who, both("""
            Trains:
            - Hold a chain: click a cart, then the one next to it. Shears let a cart loose.
            - To run on its own it needs a furnace cart and a chest cart, with coal in the chest.
            - Click the furnace: it goes away from you on its own, or stops. Sneaking, it changes the speed it runs at.
            - Coal or coal blocks: in the chest, or by clicking the furnace with them. The faster it goes, the more it burns.
            - On board: W speeds up, S brakes, let go and it holds. A and D choose the way at the next switch.
            - A powered activator rail turns off the furnace of a train that runs on its own.
            - A powered rail speeds it up when lit; unlit it stops the train, or only slows it while you hold W.
            - A lit powered rail at the end of the line sends it back.
            - Track on 4 sides is a crossing (straight on); on 3 sides a switch (with nobody aboard, the lever decides).""", """
            Trens:
            - Corrente na mão: clique num carrinho e depois no do lado. Tesoura solta.
            - Para andar sozinho: um carrinho com fornalha e um com baú, com carvão no baú.
            - Clique na fornalha: anda sozinho para longe de você, ou para. Agachado, troca a velocidade dele sozinho.
            - Carvão ou bloco de carvão: no baú, ou clicando com ele na fornalha. Quanto mais rápido, mais gasta.
            - Dentro do trem: W acelera, S freia, soltando ele mantém. A e D escolhem o próximo desvio.
            - Trilho ativador ligado desliga a fornalha do trem que anda sozinho.
            - Trilho energizado ligado acelera; desligado para o trem, ou só freia se você segurar W. No fim da linha, ligado, ele volta.
            - Trilho nos 4 lados é cruzamento (segue reto); nos 3 lados é desvio (sem ninguém dentro, vale a alavanca).""")));
        return true;
    }
}
