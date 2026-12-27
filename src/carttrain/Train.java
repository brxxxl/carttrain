package carttrain;

import static carttrain.Lang.both;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecartContainer;
import net.minecraft.world.entity.vehicle.minecart.MinecartChest;
import net.minecraft.world.entity.vehicle.minecart.MinecartFurnace;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DetectorRailBlock;
import net.minecraft.world.level.block.PoweredRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.phys.Vec3;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

/** A row of carts, the first one leading, all placed on the same stretch of track. */
final class Train {
    /** Blocks per tick lost each tick when braking. */
    static double brake = 0.015, curve = 1;
    static final double GAP = 1.5, HARD_BRAKE = 0.12, LATE_TURN = 0.06, BOOST = 0.06, DRAG = 0.15, CRAWL = 0.15, SLOPE = 0.9, ROLL = 0.4;
    static final int SIGHT = 32;
    private static final BlockState LIT = Blocks.FURNACE.defaultBlockState().setValue(net.minecraft.world.level.block.AbstractFurnaceBlock.LIT, true);

    final UUID id;
    final Rails rails;
    final List<AbstractMinecart> cars;
    /** Track from behind the last cart to a little ahead of the first one. */
    private final List<Rails.Seg> track = new ArrayList<>();
    private double[] starts = new double[1];
    private double at;
    double speed;
    boolean running;
    /** Speed the train holds: only a passenger's W raises it, or the setting below when nobody drives. */
    double want;
    /** Share of the top speed it runs at by itself. */
    double auto = 1;
    /** A passenger has used W or S. One who only sits there does not change a train that runs by itself. */
    private boolean driven;
    /** Pressed right now: 1 for W, -1 for S. */
    int gas;
    /** Fire left, in ticks of one furnace at the speed of a normal cart. */
    double burn;
    /** How fast trains burn coal: 1 is 80 seconds a coal at 8 blocks per second, 2 twice as much, 0 nothing. */
    static double fuelUse = 1;
    /** The last look in the chests found no coal: not every tick again. */
    private boolean empty;
    /** Left or right asked by a passenger for the next switch, or null. */
    private Boolean left;
    private int leftUntil;
    /** The switch that order is for, once the train has one ahead. */
    private BlockPos turnAt;
    /** Chunks of the track the train looked at, and of what comes after it. */
    private final Set<Long> sight = new HashSet<>();
    private BlockPos leaving;
    private boolean fresh = true;
    private int tick;
    private String note = "";
    private String switchNote;
    private final Set<BlockPos> mine = new HashSet<>();

    private Train(UUID id, Rails rails, List<AbstractMinecart> cars) {
        this.id = id;
        this.rails = rails;
        this.cars = cars;
    }

    // ---- building ----

    static BlockPos railOf(Rails rails, AbstractMinecart cart) {
        BlockPos p = cart.blockPosition();
        if (rails.shape(p) != null) return p;
        return rails.shape(p.below()) != null ? p.below() : null;
    }

    /** Null when the carts (first one leading) do not stand on one connected stretch of track. */
    static Train of(UUID id, Rails rails, List<AbstractMinecart> cars) {
        List<BlockPos> spots = new ArrayList<>();
        for (AbstractMinecart c : cars) {
            BlockPos p = railOf(rails, c);
            if (p == null) return null;
            spots.add(0, p);
        }
        Train t = new Train(id, rails, new ArrayList<>(cars));
        for (Rails.Seg first : rails.standing(spots.get(0))) {
            List<Rails.Seg> found = t.walk(new ArrayList<>(List.of(first)), spots, 1, 0);
            if (found == null) continue;
            Rails.Seg last = found.get(found.size() - 1);
            if (found.size() == 1 && cars.size() > 1
                && t.along(last, cars.get(0).position()) < t.along(last, cars.get(cars.size() - 1).position())) continue;
            t.track.addAll(found);
            t.measure(0);
            t.at = t.starts[found.size() - 1] + t.along(last, cars.get(0).position());
            return t.makeRoom() ? t : null;
        }
        return null;
    }

    private double along(Rails.Seg s, Vec3 p) {
        Vec3 a = s.start(), d = s.end().subtract(a);
        return Math.clamp(p.subtract(a).dot(d) / d.lengthSqr(), 0, 1) * s.length();
    }

    private List<Rails.Seg> walk(List<Rails.Seg> path, List<BlockPos> spots, int next, int steps) {
        while (next < spots.size() && path.get(path.size() - 1).pos().equals(spots.get(next))) { next++; steps = 0; }
        if (next == spots.size()) return path;
        if (steps == 5) return null;
        for (int way = 0; way < 2; way++) {
            int w = way;
            Rails.Seg n = rails.next(path.get(path.size() - 1), (p, in, options, s) -> options.get(w));
            if (n == null) return null;
            List<Rails.Seg> longer = new ArrayList<>(path);
            longer.add(n);
            List<Rails.Seg> done = walk(longer, spots, next, steps + 1);
            if (done != null) return done;
            if (n.kind() != Rails.Kind.SWITCH) return null;
        }
        return null;
    }

    /** Makes the known track long enough for the whole train. */
    private boolean makeRoom() {
        double need = (cars.size() - 1) * GAP + 0.5;
        while (at - starts[0] < need) {
            Rails.Seg n = rails.next(track.get(0).flip(), this::follow);
            if (n == null) break;
            track.add(0, n.flip());
            measure(starts[0] - n.length());
        }
        double missing = need - (at - starts[0]);
        if (missing <= 0) return true;
        while (starts[track.size()] - at < missing) {
            Rails.Seg n = rails.next(track.get(track.size() - 1), this::follow);
            if (n == null) return false;
            track.add(n);
            measure(starts[0]);
        }
        at += missing;
        return true;
    }

    private void measure(double first) {
        starts = new double[track.size() + 1];
        starts[0] = first;
        for (int i = 0; i < track.size(); i++) starts[i + 1] = starts[i] + track.get(i).length();
    }

    private int index(double x) {
        int i = track.size() - 1;
        while (i > 0 && starts[i] > x) i--;
        return i;
    }

    // ---- facts ----

    int engines() {
        int n = 0;
        for (AbstractMinecart c : cars) if (c instanceof MinecartFurnace) n++;
        return n;
    }

    boolean tender() {
        for (AbstractMinecart c : cars) if (c instanceof MinecartChest) return true;
        return false;
    }

    boolean complete() { return engines() > 0 && tender(); }

    List<Player> riders() {
        List<Player> out = new ArrayList<>();
        for (AbstractMinecart c : cars) for (Entity e : c.getBukkitEntity().getPassengers()) if (e instanceof Player p) out.add(p);
        return out;
    }

    Vec3 heading() {
        Rails.Seg s = track.get(index(at));
        return s.end().subtract(s.start()).normalize();
    }

    Set<BlockPos> body() {
        Set<BlockPos> out = new HashSet<>();
        for (int i = index(at - (cars.size() - 1) * GAP - 0.5); i <= index(at + 0.5); i++) out.add(track.get(i).pos());
        out.addAll(mine);
        return out;
    }

    // ---- orders ----

    void turn(boolean toLeft) {
        left = toLeft;
        turnAt = null;
        leftUntil = tick + 400;
    }

    /** Starts towards {@code way}; the engine only if the train has one, otherwise a push. */
    void go(Vec3 way) {
        if (speed < 0.02 && heading().dot(way) < 0) {
            Boolean asked = left;
            reverse();
            left = asked;
        }
        Rails.Seg here = track.get(index(at));
        if (speed < 0.02) leaving = here.pos();
        if (complete()) running = true;
        else if (speed < 0.12) speed += 0.04;
    }

    /** Starts the engine to run by itself. */
    void start(Vec3 way, double max) {
        go(way);
        driven = false;
        want = auto * max;
    }

    void faster(double max) {
        auto = auto > 0.99 ? 0.25 : auto + 0.25;
        if (!driven) want = auto * max;
    }

    void feed(int fuel) { burn += fuel; }

    void stop() {
        running = false;
    }

    void reverse() {
        double end = starts[track.size()], tail = at - (cars.size() - 1) * GAP;
        Collections.reverse(track);
        track.replaceAll(Rails.Seg::flip);
        Collections.reverse(cars);
        measure(0);
        at = end - tail;
        left = null;
        turnAt = null;
        leaving = null;
        fresh = true;
    }

    // ---- moving ----

    private Direction follow(BlockPos p, Direction in, List<Direction> options, RailShape shape) {
        return pick(in, options, shape, left != null && (turnAt == null || turnAt.equals(p)));
    }

    /** Left means the leftmost way there is, so straight on where the other way is to the right. */
    private Direction pick(Direction in, List<Direction> options, RailShape shape, boolean asked) {
        if (asked) {
            Direction want = left ? in.getCounterClockWise() : in.getClockWise();
            if (options.contains(want)) return want;
            if (options.contains(in)) return in;
        }
        for (Direction d : options) if (Rails.leads(shape, in.getOpposite()) && Rails.leads(shape, d)) return d;
        return options.contains(in) ? in : options.get(0);
    }

    /** The choice at a switch stays open until the first cart is on it: a lever or a passenger may still change it. */
    private void reconsider() {
        for (int i = index(at) + 1; i < track.size(); i++) {
            Rails.Seg s = track.get(i);
            if (s.kind() != Rails.Kind.SWITCH || starts[i] - at < 0.6) continue;
            if (left != null && turnAt == null) turnAt = s.pos();
            Rails.Seg n = rails.next(track.get(i - 1), this::follow);
            if (n != null && (n.out() == s.out() || n.curve() && speed * speed > curve * curve + 2 * LATE_TURN * (starts[i] - at))) continue;
            track.subList(i, track.size()).clear();
            measure(starts[0]);
            break;
        }
        for (Rails.Seg s : track) if (s.kind() != Rails.Kind.PLAIN && mine.contains(s.pos())) rails.set(s);
    }

    private void see(BlockPos p) {
        for (int d = -1; d <= 1; d += 2) {
            sight.add(CartTrain.key((p.getX() + d) >> 4, p.getZ() >> 4));
            sight.add(CartTrain.key(p.getX() >> 4, (p.getZ() + d) >> 4));
        }
    }

    private void seeBeyond(Rails.Seg s) { for (int d = 0; d <= 3; d++) see(s.pos().relative(s.out(), 16 * d)); }

    /** Highest speed now that still allows every stop and curve ahead. */
    private double allowed(double max) {
        double limit = max, reach = speed * speed / (2 * brake) + 4;
        boolean riders = !riders().isEmpty();
        if (riders) reach = Math.max(reach, SIGHT);
        int i = index(at);
        double start = starts[i];
        Rails.Seg seg = track.get(i), before = seg;
        note = "";
        switchNote = null;
        sight.clear();
        BlockPos[] asked = {turnAt};
        while (true) {
            double ahead = start - at;
            see(seg.pos());
            if (ahead > reach) {
                seeBeyond(seg);
                return limit;
            }
            double stop = Double.NaN;
            String why = "";
            if (ahead > 0.4 && rails.taken.containsKey(seg.pos()) && rails.taken.get(seg.pos()) != this) {
                stop = ahead - 1;
                why = both("track taken ahead", "trilho ocupado à frente");
            } else {
                BlockState s = rails.state(seg.pos());
                if (s.is(Blocks.POWERED_RAIL) && !s.getValue(PoweredRailBlock.POWERED) && !seg.pos().equals(leaving)
                    && ahead + seg.length() / 2 > -0.05
                    && !(driven && (gas > 0 || speed > 0.3 && speed * speed > 2 * LATE_TURN * Math.max(0, ahead + seg.length() / 2)))) {  // who drives with W goes over it, slowed by the rail
                    stop = ahead + seg.length() / 2;
                    why = both("stopped on an unlit rail (W goes on)", "parado no trilho desligado (W segue)");
                }
            }
            if (!Double.isNaN(stop)) return Math.min(limit, halt(stop, why));
            double cap = seg.curve() ? curve : seg.slope() ? SLOPE : max;
            if (cap < max) limit = Math.min(limit, Math.sqrt(cap * cap + 2 * brake * Math.max(0, ahead)));
            if (seg.kind() == Rails.Kind.SWITCH && riders && switchNote == null && ahead > 0) switchNote = describe(seg, ahead);
            start += seg.length();
            before = seg;
            Rails.Seg n;
            try {
                n = i + 1 < track.size() ? track.get(++i) : rails.next(seg, (p, in, options, shape) -> {
                    boolean first = left != null && (asked[0] == null || asked[0].equals(p));
                    asked[0] = p;
                    return pick(in, options, shape, first);
                });
                if (n != null) rails.state(n.pos());
            } catch (Rails.NotLoaded e) {
                seeBeyond(before);
                return Math.min(limit, halt(start - at - before.length() / 2, both("loading the map", "carregando o mapa")));
            }
            if (n == null) {
                double d = start - at - before.length() / 2;
                BlockState s = rails.state(before.pos());
                if (running && !driven && d < 0.02 && speed < 0.02 && s.is(Blocks.POWERED_RAIL) && s.getValue(PoweredRailBlock.POWERED)) {
                    reverse();
                    return 0;
                }
                return Math.min(limit, halt(d, both("end of the track", "fim do trilho")));
            }
            seg = n;
        }
    }

    private double halt(double distance, String why) {
        if (distance < 0.01) {
            note = why;
            return 0;
        }
        return Math.min(distance, Math.min(Math.sqrt(2 * brake * distance), Math.max(0.02, distance * 0.12)));  // the last blocks softer still
    }

    private String describe(Rails.Seg s, double ahead) {
        StringBuilder b = new StringBuilder(both("§7Switch in ", "§7Desvio em ") + (int) Math.ceil(ahead) + ":");
        List<Direction> options = new ArrayList<>();
        rails.next(before(s), (p, in, o, shape) -> { options.addAll(o); return o.get(0); });
        Direction l = s.in().getCounterClockWise(), r = s.in().getClockWise();
        if (options.contains(l)) b.append(s.out() == l ? both(" §a§lA left", " §a§lA esquerda") : both(" §7A left", " §7A esquerda"));
        if (options.contains(s.in())) b.append(s.out() == s.in() ? " §a§l" : " §7").append(options.contains(l) ? both("D straight", "D reto") : both("A straight", "A reto"));
        if (options.contains(r)) b.append(s.out() == r ? both(" §a§lD right", " §a§lD direita") : both(" §7D right", " §7D direita"));
        return b.toString();
    }

    /** Any rail that leads into {@code s}, only to ask the switch again. */
    private Rails.Seg before(Rails.Seg s) {
        BlockPos p = s.pos().relative(s.in().getOpposite());
        return new Rails.Seg(p, s.in(), s.in(), false, false, Rails.Kind.PLAIN);
    }

    void tick(CartTrain plugin) {
        tick++;
        if (riders().isEmpty()) driven = false;
        if (left != null && turnAt == null && tick > leftUntil) left = null;
        boolean engine = complete();
        double max = engine ? plugin.maxSpeed : ROLL, top;
        try {
            reconsider();
            top = allowed(Math.max(max, speed));
        } catch (Rails.NotLoaded e) {
            return;
        }
        if (engine) drive(plugin, Math.min(top, max));
        else roll(top);
        if (speed > 0 || fresh) {
            try {
                advance();
            } catch (Rails.NotLoaded e) {
                speed = 0;
            }
        }
        if (tick % 5 == 0) show();
        if (tick % 20 == 1) heap();
        if (tick % 100 == 0) plugin.save(this);
    }

    /** Share of the train that ran over a lit (or unlit) powered rail in the last tick. */
    private double onPowered(boolean lit) {
        double sum = 0;
        for (int i = 0; i < cars.size(); i++) {
            double x = at - i * GAP;
            int a = index(x - speed), b = index(x), found = 0;
            for (int k = a; k <= b; k++) {
                BlockState s = rails.state(track.get(k).pos());
                if (s.is(Blocks.POWERED_RAIL) && s.getValue(PoweredRailBlock.POWERED) == lit) found++;
            }
            sum += (double) found / (b - a + 1);
        }
        return sum / cars.size();
    }

    private double easeOff() { return Math.max(0, speed - Math.min(brake, Math.max(0.003, speed * 0.1))); }

    private void drive(CartTrain plugin, double top) {
        double push = Math.min(0.03, 0.045 * engines() / cars.size());
        if (gas != 0) driven = true;
        if (driven) {
            if (gas > 0) running = true;
            double drag = gas > 0 || speed > 0.3 ? Math.min(DRAG * onPowered(false), Math.max(0, speed - CRAWL)) : 0;
            want = gas > 0 ? Math.max(0.05, speed + (drag > 0 ? 0 : push) - drag) : gas < 0 ? Math.max(0, easeOff() - drag) : Math.min(want, speed - drag);
            if (gas <= 0 && want <= 0) running = false;
        }
        gas = 0;
        double boost = running && speed > 0 ? BOOST * onPowered(true) : 0;
        if (driven && boost > 0) want = Math.max(want, speed + boost);
        push += boost;
        if (running) top = Math.min(top, want);
        boolean fire = running && (burn > 0 || (top > 0 || speed > 0) && (!empty || tick % 10 == 0) && stoke());
        if (running && !fire) {
            if (burn <= 0 && (top > 0 || speed > 0)) note = both("no coal in the chest", "sem carvão no baú");
            top = Math.min(top, Math.max(0, speed - 0.01));
        } else if (!running) {
            top = Math.min(top, easeOff());
        }
        if (fire && (speed > 0 || top > 0)) burn -= appetite(speed);
        for (int i = 0; i < cars.size(); i++) if (cars.get(i) instanceof MinecartFurnace f) burn(f, i, fire);
        speed = speed < top ? Math.min(top, speed + push) : Math.max(top, speed - HARD_BRAKE);
        if (speed > 0) leaveBehind();
    }

    /** Fire used in a tick: it grows faster than the speed, so going fast costs more coal for the same way. */
    private double appetite(double v) { return engines() * fuelUse * Math.max(0.25, Math.pow(v / ROLL, 1.5)); }

    /** How long the fire already lit lasts at a speed. */
    String fireLeft(double v) {
        double a = appetite(v);
        long s = a <= 0 ? 0 : Math.round(Math.max(0, burn) / a / 20);
        return a <= 0 ? "∞" : s < 120 ? s + " s" : s / 60 + " min";
    }

    /** No engine: powered rails, slopes and a pushing passenger, at the speeds of a normal cart. */
    private void roll(double top) {
        Rails.Seg here = track.get(index(at));
        BlockState s = rails.state(here.pos());
        if (s.is(Blocks.POWERED_RAIL) && s.getValue(PoweredRailBlock.POWERED) && speed > 0.01) speed += 0.03;
        double pull = 0;
        for (int i = 0; i < cars.size(); i++) {
            Rails.Seg g = track.get(index(at - i * GAP));
            if (g.slope()) pull += (g.inHigh() ? 0.0078 : -0.0078) / cars.size();
        }
        speed = speed * (riders().isEmpty() ? 0.985 : 0.997) + pull;
        if (speed < -0.001) {
            double v = -speed;
            reverse();
            speed = Math.min(v, ROLL);
            return;
        }
        if (speed < 0.004 && pull == 0) speed = 0;
        speed = Math.clamp(speed, 0, Math.max(0, Math.min(top, ROLL)));
        if (speed > 0) leaveBehind();
    }

    private void leaveBehind() {
        if (leaving != null && !track.get(index(at)).pos().equals(leaving)) leaving = null;
    }

    static int fuel(ItemStack s) {
        return s.is(Items.COAL) || s.is(Items.CHARCOAL) ? 1600 : s.is(Items.COAL_BLOCK) ? 16000 : 0;
    }

    int coal() {
        int n = 0;
        for (AbstractMinecart c : cars) if (c instanceof MinecartChest box)
            for (ItemStack s : box.getItemStacks()) n += fuel(s) / 1600 * s.getCount();
        return n;
    }

    /** The cart that feeds the fire shows its coal, a higher heap the more there is; empty it is a chest again. */
    private void heap() {
        for (AbstractMinecart c : cars) {
            if (!(c instanceof MinecartChest box) || !(c.getBukkitEntity() instanceof org.bukkit.entity.Minecart m)) continue;
            int n = 0;
            for (ItemStack s : box.getItemStacks()) n += fuel(s) / 1600 * s.getCount();
            if (n == 0 || engines() == 0) bare(m);
            else {
                if (m.getDisplayBlockData().getMaterial() != org.bukkit.Material.COAL_BLOCK) m.setDisplayBlockData(org.bukkit.Material.COAL_BLOCK.createBlockData());
                int up = Math.min(6, 1 + n / 16);
                if (m.getDisplayBlockOffset() != up) m.setDisplayBlockOffset(up);
            }
        }
    }

    /**
     * The game puts the smoke of a burning furnace cart at the height of a rider's eyes. So the cart counts as cold, shows a lit furnace,
     * and the smoke leaves from above the heads of those behind it: the faster the train, the less time it has to rise, the higher it starts.
     */
    private void burn(MinecartFurnace f, int car, boolean fire) {
        f.fuel = 0;
        if (!(f.getBukkitEntity() instanceof org.bukkit.entity.Minecart m)) return;
        if (!fire) {
            bare(m);
            return;
        }
        if (f.getDisplayBlockState() != LIT) m.setDisplayBlockData(LIT.asBlockData());
        if (f.getRandom().nextInt(4) != 0) return;
        double top = f.getY();
        for (int i = car + 1; i < cars.size() && i <= car + 2; i++) top = Math.max(top, cars.get(i).getY());
        top += Math.clamp(2.7 - 0.15 / Math.max(speed, 0.01), 1.3, 2.7);
        Vec3 late = f.getDeltaMovement().normalize().scale(speed * 3);  // players see the cart about three ticks behind
        m.getWorld().spawnParticle(org.bukkit.Particle.LARGE_SMOKE, f.getX() - late.x, top, f.getZ() - late.z, 0, 0, 0.1, 0, 1);
    }

    static void bare(org.bukkit.entity.Minecart m) {
        if (m.getDisplayBlockData().getMaterial() == org.bukkit.Material.FURNACE && m instanceof org.bukkit.entity.minecart.PoweredMinecart) {
            if (((org.bukkit.craftbukkit.entity.CraftMinecart) m).getHandle().getDisplayBlockState() == LIT) m.setDisplayBlockData(null);
            return;
        }
        if (m.getDisplayBlockData().getMaterial() != org.bukkit.Material.COAL_BLOCK) return;
        m.setDisplayBlockData(null);
        m.setDisplayBlockOffset(8);
    }

    private boolean stoke() {
        for (AbstractMinecart c : cars) {
            if (!(c instanceof MinecartChest box)) continue;
            AbstractMinecartContainer inv = box;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                int f = fuel(inv.getItem(i));
                if (f == 0) continue;
                inv.removeItem(i, 1);
                inv.setChanged();
                burn = Math.max(0, burn) + f;
                empty = false;
                return true;
            }
        }
        empty = true;
        return false;
    }

    private void advance() {
        double from = at, to = at + speed;
        double lead = Math.max(3, speed * 5 + 2);
        boolean grown = false;
        while (starts[track.size()] - to < lead || grown && starts[track.size()] < to) {
            Rails.Seg n;
            try {
                n = rails.next(track.get(track.size() - 1), this::follow);
                if (n != null) rails.state(n.pos());
            } catch (Rails.NotLoaded e) {
                n = null;
            }
            if (n == null) break;
            if (n.kind() != Rails.Kind.PLAIN) {
                Train other = rails.taken.get(n.pos());
                if (rails.taken.containsKey(n.pos()) && other != this) break;
                rails.taken.put(n.pos(), this);
                rails.set(n);
                mine.add(n.pos());
                if (n.kind() == Rails.Kind.SWITCH && left != null && turnAt == null) turnAt = n.pos();
            }
            track.add(n);
            measure(starts[0]);
            grown = true;
        }
        if (to > starts[track.size()]) {
            to = starts[track.size()];
            speed = 0;
        }
        at = to;
        for (int i = 0; i < cars.size(); i++) place(i, from - i * GAP, to - i * GAP);
        if (turnAt != null) {
            boolean coming = false;
            for (int i = index(at) + 1; i < track.size(); i++) coming |= track.get(i).pos().equals(turnAt);
            if (!coming) {
                left = null;
                turnAt = null;
            }
        }
        press();
        double tail = at - (cars.size() - 1) * GAP - 1;
        int drop = 0;
        while (drop < track.size() - 1 && starts[drop + 1] < tail) drop++;
        if (drop > 0) {
            double first = starts[drop];
            track.subList(0, drop).clear();
            measure(first);
        }
        if (!mine.isEmpty()) {
            Set<BlockPos> used = new HashSet<>();
            for (Rails.Seg s : track) used.add(s.pos());
            mine.removeIf(p -> {
                if (used.contains(p)) return false;
                rails.giveBack(p);
                return true;
            });
        }
        fresh = speed > 0;
    }

    private void place(int car, double from, double to) {
        AbstractMinecart c = cars.get(car);
        int i = index(to);
        Rails.Seg s = track.get(i);
        Vec3 a = s.start(), d = s.end().subtract(a);
        Vec3 p = a.add(d.scale((to - starts[i]) / s.length()));
        float yaw = (float) Math.toDegrees(Math.atan2(d.z, d.x)), old = c.getYRot();
        if (Math.abs(net.minecraft.util.Mth.wrapDegrees(yaw - old)) > 90) yaw += 180;
        c.setPos(p.x, p.y, p.z);
        c.setYRot(net.minecraft.util.Mth.wrapDegrees(yaw));
        c.setDeltaMovement(d.normalize().scale(speed));
        c.needsSync = true;
        c.resetFallDistance();
        for (int k = index(from); k <= i; k++) {
            if (starts[k] <= from && speed > 0) continue;
            BlockPos r = track.get(k).pos();
            BlockState st = rails.state(r);
            if (st.is(Blocks.ACTIVATOR_RAIL) && st.getValue(PoweredRailBlock.POWERED) && c instanceof MinecartFurnace && !driven) running = false;
            if (driven && st.is(Blocks.ACTIVATOR_RAIL) && c.hasExactlyOnePlayerPassenger()) continue;  // it would throw the driver out
            if (st.is(Blocks.ACTIVATOR_RAIL) && c.level() instanceof net.minecraft.server.level.ServerLevel l)
                c.activateMinecart(l, r.getX(), r.getY(), r.getZ(), st.getValue(PoweredRailBlock.POWERED));
        }
    }

    /** Detector rails under the train, also those it would jump over in one tick. */
    private void press() {
        for (int i = index(at - (cars.size() - 1) * GAP - speed); i <= index(at); i++) {
            BlockPos p = track.get(i).pos();
            BlockState s = rails.state(p);
            if (!s.is(Blocks.DETECTOR_RAIL) || s.getValue(DetectorRailBlock.POWERED)) continue;
            rails.level.setBlock(p, s.setValue(DetectorRailBlock.POWERED, true), 3);
            rails.level.updateNeighborsAt(p, s.getBlock());
            rails.level.updateNeighborsAt(p.below(), s.getBlock());
            rails.level.updateNeighbourForOutputSignal(p, s.getBlock());
            rails.level.scheduleTick(p, s.getBlock(), 20);
        }
    }

    boolean onRails() {
        try {
            for (int i = index(at - (cars.size() - 1) * GAP); i <= index(at); i++) if (rails.shape(track.get(i).pos()) == null) return false;
            for (int i = index(at) + 1; i < track.size(); i++) if (rails.shape(track.get(i).pos()) == null) {
                track.subList(i, track.size()).clear();
                measure(starts[0]);
            }
        } catch (Rails.NotLoaded e) {
            return true;
        }
        return true;
    }

    private void show() {
        List<Player> riders = riders();
        if (riders.isEmpty()) return;
        StringBuilder b = new StringBuilder("§f" + Math.round(speed * 20) + both(" §7blocks/s", " §7blocos/s"));
        if (complete()) b.append(both(" §8| §7coal §f", " §8| §7carvão §f")).append(coal()).append(both(" §8| §7fire §f", " §8| §7fogo §f")).append(fireLeft(speed));
        if (switchNote != null) b.append(" §8| ").append(switchNote);
        else if (left != null) b.append(both(" §8| §7next switch: §a", " §8| §7próximo desvio: §a")).append(left ? both("left", "esquerda") : both("right", "direita"));
        if (!note.isEmpty()) b.append(" §8| §e").append(note);
        else if (complete() && !running && speed == 0) b.append(both(" §8| §eW speeds up, S brakes", " §8| §eW acelera, S freia"));
        else if (!complete()) b.append(" §8| §e").append(engines() == 0 ? both("no furnace cart", "sem carrinho com fornalha") : both("no chest cart", "sem carrinho com baú"));
        for (Player p : riders) p.sendActionBar(net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().deserialize(Lang.in(p, b.toString())));
    }

    /** Chunks the train needs, with those it will reach soon. */
    Set<Long> chunks() {
        Set<Long> out = new HashSet<>();
        if (!running && speed == 0) return out;
        for (AbstractMinecart c : cars)
            for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)
                out.add(CartTrain.key((c.blockPosition().getX() >> 4) + x, (c.blockPosition().getZ() >> 4) + z));
        out.addAll(sight);
        return out;
    }

    void letGo() {
        for (BlockPos p : mine) rails.giveBack(p);
        mine.clear();
    }

    @Override
    public String toString() {
        AbstractMinecart c = cars.get(0);
        return String.format(java.util.Locale.ROOT, "%s cars=%d speed=%.1f want=%.1f auto=%.2f running=%s burn=%.0f coal=%d at=%.2f,%.2f,%.2f heading=%s note=%s",
            id.toString().substring(0, 8), cars.size(), speed * 20, want * 20, auto, running, burn, coal(), c.getX(), c.getY(), c.getZ(),
            track.get(index(at)).out(), note);
    }
}
