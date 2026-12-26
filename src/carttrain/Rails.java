package carttrain;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.RailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.phys.Vec3;

/** Reads the rails of one world as a graph: which rail comes next and which way it leads. */
final class Rails {
    enum Kind { PLAIN, CROSSING, SWITCH }

    /** One rail travelled from the {@code in} heading to the {@code out} heading. */
    record Seg(BlockPos pos, Direction in, Direction out, boolean inHigh, boolean outHigh, Kind kind) {
        Vec3 start() { return edge(in.getOpposite(), inHigh); }
        Vec3 end() { return edge(out, outHigh); }

        private Vec3 edge(Direction side, boolean high) {
            return new Vec3(pos.getX() + 0.5 + side.getStepX() * 0.5, pos.getY() + 0.0625 + (high ? 1 : 0),
                pos.getZ() + 0.5 + side.getStepZ() * 0.5);
        }

        double length() { return curve() ? Math.sqrt(0.5) : slope() ? Math.sqrt(2) : 1; }
        boolean curve() { return in != out; }
        boolean slope() { return inHigh != outHigh; }
        Seg flip() { return new Seg(pos, out.getOpposite(), in.getOpposite(), outHigh, inHigh, kind); }
    }

    /** Picks the exit of a switch. */
    interface Chooser { Direction pick(BlockPos pos, Direction in, List<Direction> options, RailShape shape); }

    /** Returned instead of a rail when its chunk is not loaded yet. */
    static final class NotLoaded extends RuntimeException {
        NotLoaded() { super(null, null, false, false); }
    }

    record Override(RailShape original, RailShape set, boolean powered) {}

    final ServerLevel level;
    /** Switches and crossings a train has set for itself, with the shape to give back. */
    final Map<BlockPos, Override> overrides = new HashMap<>();
    /** Rails taken by a train, or by a loose cart (value null). Rebuilt every tick. */
    final Map<BlockPos, Train> taken = new HashMap<>();

    Rails(ServerLevel level) { this.level = level; }

    BlockState state(BlockPos p) {
        if (!level.hasChunk(p.getX() >> 4, p.getZ() >> 4)) throw new NotLoaded();
        return level.getBlockState(p);
    }

    RailShape liveShape(BlockPos p) {
        BlockState s = state(p);
        return s.getBlock() instanceof BaseRailBlock b ? s.getValue(b.getShapeProperty()) : null;
    }

    /** The shape the player left there, whatever a train did to it meanwhile. */
    RailShape shape(BlockPos p) {
        RailShape live = liveShape(p);
        Override o = overrides.get(p);
        return live != null && o != null && live == o.set && level.hasNeighborSignal(p) == o.powered ? o.original : live;
    }

    static Direction[] exits(RailShape s) {
        return switch (s) {
            case NORTH_SOUTH -> new Direction[]{Direction.NORTH, Direction.SOUTH};
            case EAST_WEST -> new Direction[]{Direction.WEST, Direction.EAST};
            case ASCENDING_EAST -> new Direction[]{Direction.WEST, Direction.EAST};
            case ASCENDING_WEST -> new Direction[]{Direction.EAST, Direction.WEST};
            case ASCENDING_NORTH -> new Direction[]{Direction.SOUTH, Direction.NORTH};
            case ASCENDING_SOUTH -> new Direction[]{Direction.NORTH, Direction.SOUTH};
            case SOUTH_EAST -> new Direction[]{Direction.SOUTH, Direction.EAST};
            case SOUTH_WEST -> new Direction[]{Direction.SOUTH, Direction.WEST};
            case NORTH_WEST -> new Direction[]{Direction.NORTH, Direction.WEST};
            case NORTH_EAST -> new Direction[]{Direction.NORTH, Direction.EAST};
        };
    }

    static Direction high(RailShape s) {
        return switch (s) {
            case ASCENDING_EAST -> Direction.EAST;
            case ASCENDING_WEST -> Direction.WEST;
            case ASCENDING_NORTH -> Direction.NORTH;
            case ASCENDING_SOUTH -> Direction.SOUTH;
            default -> null;
        };
    }

    static boolean leads(RailShape s, Direction side) {
        Direction[] e = exits(s);
        return e[0] == side || e[1] == side;
    }

    static RailShape flat(Direction a, Direction b) {
        for (RailShape s : RailShape.values()) if (high(s) == null && a != b && leads(s, a) && leads(s, b)) return s;
        return null;
    }

    /** Is there a rail on that side whose own track runs into this one? */
    private boolean joined(BlockPos p, Direction side) {
        BlockPos q = p.relative(side);
        RailShape s = shape(q);
        if (s != null) return leads(s, side.getOpposite()) && high(s) != side.getOpposite();
        s = shape(q.below());
        return s != null && high(s) == side.getOpposite();
    }

    /** The rail after {@code from}, or null at the end of the track. */
    Seg next(Seg from, Chooser chooser) {
        BlockPos p = from.pos.relative(from.out);
        if (from.outHigh) p = p.above();
        RailShape s = shape(p);
        Direction back = from.out.getOpposite();
        if (s == null) {
            p = p.below();
            s = shape(p);
            if (s == null || high(s) != back) return null;
            return new Seg(p, from.out, from.out, true, false, Kind.PLAIN);
        }
        if (high(s) == back) return null;
        return enter(p, from.out, s, chooser);
    }

    private Seg enter(BlockPos p, Direction d, RailShape s, Chooser chooser) {
        Direction back = d.getOpposite();
        if (high(s) == null) {
            List<Direction> options = new ArrayList<>(3);
            for (Direction side : Direction.Plane.HORIZONTAL) if (side != back && joined(p, side)) options.add(side);
            if (options.size() == 3) return new Seg(p, d, d, false, false, Kind.CROSSING);
            if (options.size() == 2 && state(p).getBlock() instanceof RailBlock)
                return new Seg(p, d, chooser.pick(p, d, options, s), false, false, Kind.SWITCH);
        }
        if (!leads(s, back)) return null;
        Direction[] e = exits(s);
        Direction out = e[0] == back ? e[1] : e[0];
        return new Seg(p, d, out, false, high(s) == out, Kind.PLAIN);
    }

    /** Both ways of standing on the rail at {@code p}. */
    List<Seg> standing(BlockPos p) {
        RailShape s = shape(p);
        if (s == null) return List.of();
        List<Seg> out = new ArrayList<>();
        if (high(s) == null) {
            List<Direction> sides = new ArrayList<>(4);
            for (Direction side : Direction.Plane.HORIZONTAL) if (joined(p, side)) sides.add(side);
            Kind kind = sides.size() == 4 ? Kind.CROSSING : sides.size() == 3 && state(p).getBlock() instanceof RailBlock ? Kind.SWITCH : Kind.PLAIN;
            if (kind != Kind.PLAIN) for (Direction from : sides) for (Direction to : sides)
                if (from != to && (kind == Kind.SWITCH || to == from.getOpposite())) out.add(new Seg(p, from.getOpposite(), to, false, false, kind));
        }
        if (!out.isEmpty()) return out;
        Direction[] e = exits(s);
        Seg one = new Seg(p, e[0].getOpposite(), e[1], false, high(s) == e[1], Kind.PLAIN);
        return List.of(one, one.flip());
    }

    /** Turns the rail itself to the way the train takes, so the client draws the cart on it. */
    void set(Seg seg) {
        BlockState s = state(seg.pos);
        if (!(s.getBlock() instanceof BaseRailBlock b)) return;
        RailShape want = flat(seg.in.getOpposite(), seg.out), now = s.getValue(b.getShapeProperty());
        if (want == null || want == now || !b.getShapeProperty().getPossibleValues().contains(want)) return;
        Override old = overrides.get(seg.pos);
        overrides.put(seg.pos, new Override(old != null && old.set == now ? old.original : now, want, level.hasNeighborSignal(seg.pos)));
        level.setBlock(seg.pos, s.setValue(b.getShapeProperty(), want), 2 | 16);
    }

    void giveBack(BlockPos p) {
        Override o = overrides.remove(p);
        if (o == null || !level.hasChunk(p.getX() >> 4, p.getZ() >> 4)) return;
        BlockState s = level.getBlockState(p);
        if (s.getBlock() instanceof BaseRailBlock b && s.getValue(b.getShapeProperty()) == o.set && level.hasNeighborSignal(p) == o.powered)
            level.setBlock(p, s.setValue(b.getShapeProperty(), o.original), 2 | 16);
    }
}
