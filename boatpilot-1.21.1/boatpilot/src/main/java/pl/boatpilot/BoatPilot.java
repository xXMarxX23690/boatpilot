package pl.boatpilot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.*;

// Fabric 1.21.1 (mapowania Yarn)
public class BoatPilot implements ClientModInitializer {
    private final List<Vec3d> points = new ArrayList<>();
    private KeyBinding add, toggle, clear, scan;
    private boolean loop = true;
    private boolean scanned;
    private boolean active;
    private int target;
    private float lastYaw;

    private static final double RADIUS = 4.0;   // kiedy punkt zaliczony
    private static final float DAMPING = 4.0f;  // większe = mniej zarzucania
    private static final float DEADZONE = 3.0f; // stopnie

    private static KeyBinding key(String name, int code) {
        return KeyBindingHelper.registerKeyBinding(
            new KeyBinding(name, InputUtil.Type.KEYSYM, code, "BoatPilot"));
    }

    @Override
    public void onInitializeClient() {
        add = key("Dodaj punkt", GLFW.GLFW_KEY_K);
        toggle = key("Start/Stop", GLFW.GLFW_KEY_J);
        clear = key("Wyczysc trase", GLFW.GLFW_KEY_L);
        scan = key("Skanuj tor", GLFW.GLFW_KEY_H);
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient mc) {
        if (mc.player == null) return;

        while (add.wasPressed()) {
            loop = true;
            scanned = false;
            points.add(mc.player.getPos());
            msg(mc, "Punkt " + points.size());
        }
        while (scan.wasPressed()) {
            stop(mc);
            msg(mc, scanTrack(mc) ? "Trasa: " + points.size() + " punktow" : "Wsiadz do lodki na lodzie");
        }
        while (clear.wasPressed()) {
            points.clear();
            stop(mc);
            msg(mc, "Trasa wyczyszczona");
        }
        while (toggle.wasPressed()) {
            if (active) {
                stop(mc);
            } else if (!points.isEmpty()) {
                active = true;
                target = 0;
                lastYaw = mc.player.getVehicle() != null ? mc.player.getVehicle().getYaw() : 0;
            }
            msg(mc, active ? "Autopilot ON" : "Autopilot OFF");
        }

        if (!active) return;
        if (!(mc.player.getVehicle() instanceof BoatEntity boat) || mc.currentScreen != null) {
            stop(mc);
            return;
        }

        // zeskanowana trasa: pomin miniete punkty, zeby lodka nie zawracala
        for (int i = 0; scanned && i < 5; i++) {
            if (!loop && target >= points.size() - 1) break;
            Vec3d cur = points.get(target);
            Vec3d next = points.get((target + 1) % points.size());
            double toNext = Math.hypot(next.x - boat.getX(), next.z - boat.getZ());
            if (toNext >= Math.hypot(next.x - cur.x, next.z - cur.z)) break;
            target = (target + 1) % points.size();
        }

        Vec3d p = points.get(target);
        double dx = p.x - boat.getX();
        double dz = p.z - boat.getZ();
        if (Math.sqrt(dx * dx + dz * dz) < RADIUS) {
            if (!loop && target == points.size() - 1) stop(mc); // meta
            else target = (target + 1) % points.size();
            return;
        }

        float wanted = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float diff = MathHelper.wrapDegrees(wanted - boat.getYaw());
        float turnSpeed = MathHelper.wrapDegrees(boat.getYaw() - lastYaw);
        lastYaw = boat.getYaw();
        float steer = diff - turnSpeed * DAMPING;

        double speed = boat.getVelocity().horizontalLength(); // bloki/tick
        mc.options.leftKey.setPressed(steer < -DEADZONE);
        mc.options.rightKey.setPressed(steer > DEADZONE);
        mc.options.forwardKey.setPressed(Math.abs(diff) < 50 || speed < 0.5);
        mc.options.backKey.setPressed(Math.abs(diff) > 100 && speed > 1.0);
    }

    private static boolean ice(MinecraftClient mc, BlockPos p) {
        return mc.world.getBlockState(p).isIn(BlockTags.ICE);
    }

    private record Node(BlockPos pos, double cost) {}

    // Szuka drogi po plaskim lodzie przed lodka, trzymajac sie srodka toru
    private boolean scanTrack(MinecraftClient mc) {
        if (!(mc.player.getVehicle() instanceof BoatEntity boat)) return false;
        BlockPos start = BlockPos.ofFloored(boat.getX(), boat.getY() - 0.1, boat.getZ());
        if (!ice(mc, start)) return false;
        double yaw = Math.toRadians(boat.getYaw());
        double fx = -Math.sin(yaw), fz = Math.cos(yaw);

        Map<BlockPos, Double> cost = new HashMap<>();
        Map<BlockPos, BlockPos> from = new HashMap<>();
        Map<BlockPos, Integer> steps = new HashMap<>();
        PriorityQueue<Node> queue = new PriorityQueue<>(Comparator.comparingDouble(Node::cost));
        cost.put(start, 0.0);
        steps.put(start, 0);
        queue.add(new Node(start, 0));
        BlockPos end = start;

        while (!queue.isEmpty() && cost.size() < 40000) {
            Node n = queue.poll();
            if (n.cost() > cost.get(n.pos())) continue;
            if (steps.get(n.pos()) > steps.get(end)) end = n.pos();
            for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                BlockPos next = n.pos().add(x, 0, z);
                if ((x == 0 && z == 0) || !ice(mc, next)) continue;
                // bariera tuz za startem, zeby nie jechac pod prad
                double rx = next.getX() - start.getX(), rz = next.getZ() - start.getZ();
                double along = rx * fx + rz * fz;
                double side = Math.abs(rx * fz - rz * fx);
                if (along < -1 && along > -4 && side < 12) continue;
                int free = 0; // odleglosc od bandy
                while (free < 4 && clearRing(mc, next, free + 1)) free++;
                double c = n.cost() + Math.hypot(x, z) * (1 + (4 - free) * 1.5);
                if (c < cost.getOrDefault(next, Double.MAX_VALUE)) {
                    cost.put(next, c);
                    from.put(next, n.pos());
                    steps.put(next, steps.get(n.pos()) + 1);
                    queue.add(new Node(next, c));
                }
            }
        }

        List<BlockPos> path = new ArrayList<>();
        for (BlockPos p = end; p != null; p = from.get(p)) path.add(p);
        Collections.reverse(path);
        points.clear();
        scanned = true;
        for (int i = 3; i < path.size(); i += 3) points.add(Vec3d.ofCenter(path.get(i)));
        loop = end.isWithinDistance(start, 14);
        return !points.isEmpty();
    }

    private static boolean clearRing(MinecraftClient mc, BlockPos c, int r) {
        for (int i = -r; i <= r; i++) {
            if (!ice(mc, c.add(i, 0, r)) || !ice(mc, c.add(i, 0, -r))
                || !ice(mc, c.add(r, 0, i)) || !ice(mc, c.add(-r, 0, i))) return false;
        }
        return true;
    }

    private void stop(MinecraftClient mc) {
        active = false;
        mc.options.leftKey.setPressed(false);
        mc.options.rightKey.setPressed(false);
        mc.options.forwardKey.setPressed(false);
        mc.options.backKey.setPressed(false);
    }

    private void msg(MinecraftClient mc, String s) {
        mc.player.sendMessage(Text.literal(s), true);
    }
}
