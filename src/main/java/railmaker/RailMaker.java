package railmaker;

import java.util.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

public class RailMaker implements ModInitializer {
    enum Style {
        STONE(Blocks.STONE_BRICKS), MINE(Blocks.OAK_PLANKS), METRO(Blocks.SMOOTH_STONE);
        final Block base;
        Style(Block base) { this.base = base; }
    }

    static class Session {
        final List<BlockPos> points = new ArrayList<>();
        List<BlockPos> track = List.of();
        ServerLevel level;
        Style style = Style.STONE;
        ServerLevel undoLevel;
        LinkedHashMap<BlockPos, BlockState> undo = new LinkedHashMap<>();
    }

    private final Map<UUID, Session> sessions = new HashMap<>();
    private int ticks;

    private Session session(ServerPlayer p) {
        return sessions.computeIfAbsent(p.getUUID(), id -> new Session());
    }

    @Override
    public void onInitialize() {
        // The wand is a blaze rod, so the mod needs no textures.
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (hand != InteractionHand.MAIN_HAND || !(player instanceof ServerPlayer p)
                    || !p.isCreative() || !p.getMainHandItem().is(Items.BLAZE_ROD))
                return InteractionResult.PASS;
            Session s = session(p);
            ServerLevel level = (ServerLevel) p.level();
            if (s.level != level) s.points.clear();
            s.level = level;
            BlockPos point = hit.getBlockPos().above();
            s.points.add(point);
            s.track = plan(s.points);
            p.sendSystemMessage(Component.literal("Point " + s.points.size() + " set. /rail build when ready."));
            return InteractionResult.SUCCESS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % 10 != 0) return;
            for (Session s : sessions.values()) {
                for (BlockPos b : s.track) {
                    s.level.sendParticles(ParticleTypes.HAPPY_VILLAGER,
                            b.getX() + 0.5, b.getY() + 0.2, b.getZ() + 0.5, 1, 0, 0, 0, 0);
                }
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> {
            var root = Commands.literal("rail")
                    .then(Commands.literal("build").executes(c -> run(c.getSource(), this::build)))
                    .then(Commands.literal("undo").executes(c -> run(c.getSource(), this::undo)))
                    .then(Commands.literal("clear").executes(c -> run(c.getSource(), s -> {
                        s.points.clear();
                        s.track = List.of();
                        return "Points cleared.";
                    })));
            for (Style style : Style.values()) {
                root.then(Commands.literal(style.name().toLowerCase(Locale.ROOT))
                        .executes(c -> run(c.getSource(), s -> {
                            s.style = style;
                            return "Style: " + style.name();
                        })));
            }
            dispatcher.register(root);
        });
    }

    private interface Action { String apply(Session s); }

    private int run(CommandSourceStack source, Action action)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer p = source.getPlayerOrException();
        String message = p.isCreative() ? action.apply(session(p)) : "RailMaker works in creative mode only.";
        source.sendSuccess(() -> Component.literal(message), false);
        return 1;
    }

    // Smooth curve through the points, turned into cells that only step N/S/E/W.
    static List<BlockPos> plan(List<BlockPos> pts) {
        if (pts.size() < 2) return List.of();
        List<int[]> cells = new ArrayList<>(); // x, z, wanted y
        int x = pts.get(0).getX(), z = pts.get(0).getZ();
        cells.add(new int[] {x, z, pts.get(0).getY()});
        for (int i = 0; i < pts.size() - 1; i++) {
            BlockPos a = pts.get(Math.max(i - 1, 0)), b = pts.get(i);
            BlockPos c = pts.get(i + 1), d = pts.get(Math.min(i + 2, pts.size() - 1));
            int steps = (int) Math.sqrt(b.distSqr(c)) * 4 + 1;
            for (int n = 1; n <= steps; n++) {
                double t = (double) n / steps;
                int tx = (int) Math.round(spline(a.getX(), b.getX(), c.getX(), d.getX(), t));
                int tz = (int) Math.round(spline(a.getZ(), b.getZ(), c.getZ(), d.getZ(), t));
                int y = (int) Math.round(b.getY() + (c.getY() - b.getY()) * t);
                while (x != tx || z != tz) {
                    if (Math.abs(tx - x) >= Math.abs(tz - z)) x += Integer.signum(tx - x);
                    else z += Integer.signum(tz - z);
                    // Cut small loops so the track never crosses itself.
                    int seen = -1;
                    for (int k = 0; k < cells.size(); k++)
                        if (cells.get(k)[0] == x && cells.get(k)[1] == z) seen = k;
                    if (seen >= 0) cells.subList(seen + 1, cells.size()).clear();
                    else cells.add(new int[] {x, z, y});
                }
            }
        }
        // Slopes must be straight and at most one block per step.
        List<BlockPos> out = new ArrayList<>();
        int y = cells.get(0)[2];
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0 && straight(cells, i) && straight(cells, i - 1))
                y += Integer.signum(cells.get(i)[2] - y);
            out.add(new BlockPos(cells.get(i)[0], y, cells.get(i)[1]));
        }
        return out;
    }

    static boolean straight(List<int[]> c, int i) {
        if (i <= 0 || i >= c.size() - 1) return true;
        return c.get(i - 1)[0] == c.get(i + 1)[0] || c.get(i - 1)[1] == c.get(i + 1)[1];
    }

    static double spline(double a, double b, double c, double d, double t) {
        return 0.5 * (2 * b + (c - a) * t + (2 * a - 5 * b + 4 * c - d) * t * t
                + (3 * b - a - 3 * c + d) * t * t * t);
    }

    private String build(Session s) {
        List<BlockPos> track = s.track;
        if (track.size() < 2) return "Set at least 2 points with a blaze rod first.";
        s.undoLevel = s.level;
        s.undo = new LinkedHashMap<>();
        Set<Integer> powered = new HashSet<>();
        int since = 8;
        for (int i = 0; i < track.size(); i++, since++) {
            boolean flat = i == 0 || i == track.size() - 1
                    || (track.get(i - 1).getY() == track.get(i).getY()
                    && track.get(i + 1).getY() == track.get(i).getY()
                    && (track.get(i - 1).getX() == track.get(i + 1).getX()
                    || track.get(i - 1).getZ() == track.get(i + 1).getZ()));
            if (since >= 8 && flat) { powered.add(i); since = 0; }
        }
        // Bases, headroom and pillars first, rails last.
        for (int i = 0; i < track.size(); i++) {
            BlockPos at = track.get(i);
            set(s, at.below(), powered.contains(i) ? Blocks.REDSTONE_BLOCK : s.style.base);
            for (int h = 0; h < 3; h++) set(s, at.above(h), Blocks.AIR);
            if (i % 6 == 0) {
                BlockPos down = at.below(2);
                for (int n = 0; n < 40 && (s.level.getBlockState(down).isAir()
                        || !s.level.getFluidState(down).isEmpty()); n++, down = down.below())
                    set(s, down, s.style.base);
            }
        }
        for (int i = 0; i < track.size(); i++)
            set(s, track.get(i), powered.contains(i) ? Blocks.POWERED_RAIL : Blocks.RAIL);
        s.points.clear();
        s.track = List.of();
        return "Built " + track.size() + " rails. /rail undo to revert.";
    }

    private void set(Session s, BlockPos pos, Block block) {
        if (s.level.getBlockEntity(pos) != null) return; // never destroy chests etc.
        s.undo.putIfAbsent(pos.immutable(), s.level.getBlockState(pos));
        s.level.setBlock(pos, block.defaultBlockState(), 3);
    }

    private String undo(Session s) {
        if (s.undo.isEmpty()) return "Nothing to undo.";
        List<BlockPos> changed = new ArrayList<>(s.undo.keySet());
        Collections.reverse(changed);
        // Flag 2 | 16: update clients without popping rails off as items.
        for (BlockPos pos : changed) s.undoLevel.setBlock(pos, s.undo.get(pos), 18);
        s.undo.clear();
        return "Last railway removed.";
    }
}
