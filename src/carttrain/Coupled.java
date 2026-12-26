package carttrain;

import java.lang.reflect.Field;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.MinecartBehavior;
import net.minecraft.world.entity.vehicle.minecart.OldMinecartBehavior;

/** Replaces the movement of a coupled cart: it stays where its train puts it. */
final class Coupled extends OldMinecartBehavior {
    private static final Field FIELD;

    static {
        try {
            FIELD = AbstractMinecart.class.getDeclaredField("behavior");
            FIELD.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final MinecartBehavior vanilla;

    private Coupled(AbstractMinecart cart) {
        super(cart);
        vanilla = cart.getBehavior();
    }

    @Override
    public void tick() {}

    @Override
    public boolean pushAndPickupEntities() { return false; }

    private static void put(AbstractMinecart cart, MinecartBehavior b) {
        try {
            FIELD.set(cart, b);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    static void hold(AbstractMinecart cart) {
        if (!(cart.getBehavior() instanceof Coupled)) put(cart, new Coupled(cart));
    }

    static void release(AbstractMinecart cart) {
        if (cart.getBehavior() instanceof Coupled c) put(cart, c.vanilla);
    }
}
